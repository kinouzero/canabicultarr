import { instanceDate } from './date-time.ts';
import { computed, onScopeDispose, reactive, ref, watch } from 'vue';
import { locationsApi } from '../api/locations';
import { plantsApi, type Plant, type PlantInput } from '../api/plants';
import type { LocationContext } from '../api/types';
import { useFieldErrors } from './field-errors';
import { lifecycleStages, nextRegularStage, phaseDefinition } from './lifecycle';
import { seedStockEmpty, type PlantStrainChoice } from './strain-stock';

export function usePlantEditor(fallbackLocation: () => LocationContext | null) {
  let requestId = '';
  const formOpen = ref(false);
  const editing = ref<Plant | null>(null);
  const cuttingSource = ref<Plant | null>(null);
  const location = ref<LocationContext | null>(null);
  const strain = ref<PlantStrainChoice | null>(null);
  const summarySensorIds = ref<string[] | null>(null);
  const linkedDevices = ref<Plant['devices']>([]);
  const form = reactive({ name: '', notes: '', strainChangeReason: '', startedAt: '', planned: false, isMother: false, quantity: 1 });
  const strainLocked = computed(() => !!cuttingSource.value || !!editing.value?.isCutting || !!editing.value?.cuttingsCount);
  const insufficientSeeds = computed(() => !editing.value && !cuttingSource.value && seedStockEmpty(strain.value));
  const locationPending = ref(false);
  let manualLocation = false;
  let locationRequest = 0;
  const durationDays = ref<Record<string, number | ''>>({});
  const editableDurations = computed(() =>
    Object.entries(durationDays.value).filter(([stage]) => !form.isMother || stage !== 'growth'),
  );
  const originalDurations = computed(() => {
    const snapshot = editing.value?.durationSnapshot;
    return { ...snapshot?.durations, ...snapshot?.original_durations };
  });
  const editorTab = ref('general');
  const recordValidation = useFieldErrors(
    () => ({
      name: { id: 'plant-name', message: 'plants.validation.name' },
      strain_id: { id: 'plant-strain-select', message: 'plants.validation.strain' },
      strain_change_reason: { id: 'plant-strain-change-reason', message: 'plants.validation.strainChangeReason' },
      location: { id: 'plant-location-field', message: 'plants.validation.location' },
      duration_overrides: { id: 'plant-durations', message: 'catalog.validation.duration' },
      device_ids: { id: 'plant-devices-field', message: 'plants.errors.deviceUnavailable' },
      summary_sensor_ids: { id: 'plant-summary-channels', message: 'plants.validation.channels' },
      quantity: { id: 'plant-quantity', message: 'plants.validation.batchQuantity' },
      started_at: { id: 'plant-started', message: 'plants.errors.timeInvalid' },
      notes: { id: 'plant-notes', message: 'plants.validation.notes' },
    }),
    () => ({
      name: form.name,
      strain_id: strain.value?.id,
      strain_change_reason: form.strainChangeReason,
      location: location.value ? `${location.value.type}:${location.value.id}` : null,
      duration_overrides: JSON.stringify(durationDays.value),
      device_ids: linkedDevices.value.map((row) => row.id),
      summary_sensor_ids: summarySensorIds.value,
      quantity: form.quantity,
      started_at: form.startedAt,
      notes: form.notes,
    }),
  );
  const strainChanged = computed(() => !!editing.value && !!strain.value && strain.value.id !== editing.value.strain.id);
  const editBaseline = ref('');
  function editSnapshot() {
    return JSON.stringify([
      form,
      durationDays.value,
      strain.value?.id ?? null,
      location.value ? [location.value.type, location.value.id] : null,
      linkedDevices.value.map((device) => device.id).sort(),
      summarySensorIds.value,
    ]);
  }
  const editDirty = computed(() => formOpen.value && editSnapshot() !== editBaseline.value);
  function revealRecordErrors() {
    const tabs = Object.keys(recordValidation.fields.value).map((field) =>
      field === 'duration_overrides' ? 'durations' : field === 'notes' ? 'notes' : ['device_ids', 'summary_sensor_ids'].includes(field) ? 'hardware' : 'general',
    );
    const first = (['general', 'durations', 'hardware', 'notes'] as const).find((tab) => tabs.includes(tab));
    if (first) editorTab.value = first;
  }
  watch([formOpen, () => form.planned], async ([open]) => {
    const current = ++locationRequest;
    locationPending.value = false;
    if (!open || editing.value || manualLocation) return;
    const fallback = cuttingSource.value?.location ?? fallbackLocation();
    const stage = cuttingSource.value ? phaseDefinition('cutting') : form.planned
      ? phaseDefinition('planned')
      : nextRegularStage(lifecycleStages.value, 0);
    const target = stage?.target_location;
    const chooseDefault = (value: LocationContext | null) => {
      const pristine = !editDirty.value;
      location.value = value;
      if (pristine) editBaseline.value = editSnapshot();
    };
    if (!target) {
      chooseDefault(fallback);
      return;
    }
    locationPending.value = true;
    try {
      const row = await locationsApi.context(target.type, target.id);
      if (current === locationRequest && formOpen.value && !manualLocation)
        chooseDefault(row.disabled ? fallback : row.context);
    } catch {
      if (current === locationRequest && formOpen.value && !manualLocation) chooseDefault(fallback);
    } finally {
      if (current === locationRequest) locationPending.value = false;
    }
  });
  function markLocationChosen() {
    manualLocation = true;
  }
  onScopeDispose(() => {
    locationRequest++;
  });

  function startEdit(plant: Plant | null, initialStrain: PlantStrainChoice | null, source: Plant | null = null) {
    editing.value = plant;
    cuttingSource.value = source;
    durationDays.value = {};
    if (plant) {
      for (const { id } of lifecycleStages.value) {
        if (id === 'cutting' && !plant.isCutting) continue;
        const days = plant.durationSnapshot.durations[id];
        if (days != null) durationDays.value[id] = days;
      }
    }
    strain.value = plant?.strain ?? source?.strain ?? initialStrain;
    location.value = plant?.location ?? source?.location ?? fallbackLocation();
    manualLocation = false;
    linkedDevices.value = [...(plant?.devices ?? [])];
    summarySensorIds.value = plant?.summarySensorIds ? [...plant.summarySensorIds] : null;
    Object.assign(form, {
      name: plant?.givenName ?? '',
      notes: plant?.notes ?? '',
      strainChangeReason: '',
      startedAt: '',
      planned: false,
      isMother: plant?.isMother ?? false,
      quantity: 1,
    });
    recordValidation.clear();
    editorTab.value = 'general';
    editBaseline.value = editSnapshot();
    requestId = crypto.randomUUID();
    formOpen.value = true;
  }

  function validatedInput(): PlantInput | null {
    recordValidation.clear();
    if (editableDurations.value.some(([, days]) => days !== '' && (!Number.isInteger(days) || days < 1 || days > 3650)))
      recordValidation.set('duration_overrides');
    if (form.name.length > 120) recordValidation.set('name');
    if (!strain.value) recordValidation.set('strain_id');
    if (insufficientSeeds.value) recordValidation.set('strain_id', 'plants.errors.seedStockEmpty');
    if (!editing.value && (!Number.isInteger(form.quantity) || form.quantity < 1 || form.quantity > 20))
      recordValidation.set('quantity', 'plants.validation.batchQuantity');
    if (strainChanged.value && (!form.strainChangeReason.trim() || form.strainChangeReason.length > 2000))
      recordValidation.set('strain_change_reason');
    if (!location.value) recordValidation.set('location');
    if (form.notes.length > 2000) recordValidation.set('notes');
    if (!editing.value && !form.planned && form.startedAt) {
      const date = instanceDate(form.startedAt);
      if (!Number.isFinite(date.getTime()) || date.getUTCFullYear() < 2000 || date.getTime() > Date.now())
        recordValidation.set('started_at');
    }
    if (Object.keys(recordValidation.fields.value).length || !location.value || !strain.value) {
      revealRecordErrors();
      void recordValidation.focus();
      return null;
    }
    const input: PlantInput = {
      name: form.name.trim() || null,
      notes: form.notes || null,
      location: { type: location.value.type, id: location.value.id },
      device_ids: linkedDevices.value.map((device) => device.id),
      summary_sensor_ids: summarySensorIds.value,
    };
    if (editing.value) {
      input.version = editing.value.version;
      if (editing.value.phase === 'growth' && form.isMother !== !!editing.value.isMother) input.is_mother = form.isMother;
      const snapshot = editing.value.durationSnapshot;
      for (const [phase, days] of editableDurations.value) {
        const original = originalDurations.value[phase];
        const value = days === '' ? original : days;
        if (value != null && value !== snapshot.durations[phase]) {
          input.duration_overrides ??= {};
          input.duration_overrides[phase] = value === original ? null : value;
        }
      }
      if (strainChanged.value) {
        input.strain_id = strain.value.id;
        input.strain_change_reason = form.strainChangeReason.trim();
      }
    } else {
      input.request_id = requestId;
      input.strain_id = strain.value.id;
      if (cuttingSource.value) input.source_plant_id = cuttingSource.value.id;
      input.planned = form.planned;
      input.started_at = form.planned || !form.startedAt ? null : instanceDate(form.startedAt).toISOString();
      input.use_selected_location = true;
    }
    return input;
  }

  async function persist(input: PlantInput) {
    if (editing.value) return plantsApi.update(editing.value.id, input);
    if (form.quantity > 1) return (await plantsApi.createBatch(input, form.quantity))[0]!;
    return plantsApi.create(input);
  }

  return {
    formOpen,
    editing,
    cuttingSource,
    strainLocked,
    insufficientSeeds,
    editableDurations,
    originalDurations,
    durationDays,
    form,
    location,
    strain,
    summarySensorIds,
    linkedDevices,
    locationPending,
    editorTab,
    recordValidation,
    strainChanged,
    editDirty,
    revealRecordErrors,
    startEdit,
    markLocationChosen,
    validatedInput,
    persist,
  };
}
