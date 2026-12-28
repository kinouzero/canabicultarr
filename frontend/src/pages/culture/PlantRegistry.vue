<script setup lang="ts">
import PlantLabel from '../../components/PlantLabel.vue';
import PlantActionIdentity from '../../components/PlantActionIdentity.vue';
import PlantReview from '../../components/PlantReview.vue';
import { stageDelay } from '../../lib/action-delay';
import { useRowSelection } from '../../lib/row-selection';
import LocationTrail from '../../components/LocationTrail.vue';
import { useFeedback } from '../../lib/feedback';
import AppSwitch from '../../components/AppSwitch.vue';
import PlantBadges from '../../components/PlantBadges.vue';
import RecordPager from '../../components/RecordPager.vue';
import RecordQrButton from '../../components/RecordQrButton.vue';
import AppTabs from '../../components/AppTabs.vue';
import { NTabPane } from 'naive-ui';
import DisclosureSummary from '../../components/DisclosureSummary.vue';
import CollectionViewToggle from '../../components/CollectionViewToggle.vue';
import CollectionLayout from '../../components/CollectionLayout.vue';
import { registerModuleMessages } from '../../lib/locale-messages';
import { plantDetailReadings } from '../../lib/plant-readings';
import PlantHardwareIdentity from '../../components/PlantHardwareIdentity.vue';
import PumpControl from '../../components/PumpControl.vue';
import PlantContainerDialog from '../../components/PlantContainerDialog.vue';
import PlantInventoryFields from '../../components/PlantInventoryFields.vue';
import PlantActionTabs from '../../components/PlantActionTabs.vue';
import { emptyInventoryDraft, stockCommentContext, fertilizerPayload, substratePayload, containerPayload } from '../../lib/plant-inventory';
import PlantBatchActions from '../../components/PlantBatchActions.vue';
import { usePlantEditor } from '../../lib/plant-editor';
import { defaultWateringChoice, hasCareDraft, plantActionTab, usePlantCareValidation } from '../../lib/plant-care-form';
import DiscardChangesDialog from '../../components/DiscardChangesDialog.vue';
import { useUnsavedChanges } from '../../lib/unsaved-changes';
import ConfirmRecordDeletion from '../../components/ConfirmRecordDeletion.vue';
import { photosApi } from '../../api/photos';
import { useRouter } from 'vue-router';
import { useCollectionPageSize } from '../../lib/collection-page-size';
import CollectionPagination from '../../components/CollectionPagination.vue';
import { useRememberDisclosure } from '../../lib/disclosure-preferences';
import FilterPanel from '../../components/FilterPanel.vue';
import ResetFilters from '../../components/ResetFilters.vue';
import { useStrainFilters } from '../../lib/strain-filters';
import StrainTraitFilters from '../../components/StrainTraitFilters.vue';
import { useCollectionSort, sortOptions } from '../../lib/collection-sorting';
import SortSelect from '../../components/SortSelect.vue';
import PageTitle from '../../components/PageTitle.vue';
import { phaseKeys as plantPhases, durationLabel, phaseLabel, availablePlantActions, actionLabel, actionDefinition } from '../../lib/lifecycle';
import { queryField, useCollectionQuery } from '../../lib/collection-query';
import { usePlantAge } from '../../lib/plant-age';
import { plantTitle } from '../../lib/plant-title';
import NotesEditor from '../../components/NotesEditor.vue';
import RichNotes from '../../components/RichNotes.vue';
import { builtInMaintenanceTypes, canRecordMaintenance, maintenanceLabel } from '../../lib/plant-maintenance';
import PlantPhotoCard from '../../components/PlantPhotoCard.vue';
import PlantTable from '../../components/PlantTable.vue';
import PlantPhaseIcon from '../../components/PlantPhaseIcon.vue';
import ListActionButton from '../../components/ListActionButton.vue';
import { plantActionIcon } from '../../lib/plant-action-icon';
import { formatDateTime, instanceDate } from '../../lib/date-time';
import PlantExpectedActions from '../../components/PlantExpectedActions.vue';
import PlantActionFields from '../../components/PlantActionFields.vue';
import CommentField from '../../components/CommentField.vue';
import FormDialog from '../../components/FormDialog.vue';
import DetailDialog from '../../components/DetailDialog.vue';
import AppIcon from '../../components/AppIcon.vue';
import PhotoGallery from '../../components/PhotoGallery.vue';
import RecordPhotoActions from '../../components/RecordPhotoActions.vue';
import PlantChannelSelection from '../../components/PlantChannelSelection.vue';
import RecordDurations from '../../components/RecordDurations.vue';
import DurationInput from '../../components/DurationInput.vue';
import PlantWateringSummary from '../../components/PlantWateringSummary.vue';
import PlantReadings from '../../components/PlantReadings.vue';
import PlantStrainSummary from '../../components/PlantStrainSummary.vue';
import PlantTimeline from '../../components/PlantTimeline.vue';
import '../../styles/record-details.css';
import { defineAsyncComponent, watch, useId, computed, nextTick, onMounted, onUnmounted, reactive, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton as Button } from 'naive-ui';
import { NCard as Card } from 'naive-ui';
import { NInput as InputText } from 'naive-ui';
import Message from '../../components/AppMessage.vue';
import PlantActionAttachments from '../../components/PlantActionAttachments.vue';
import PlantFormSelectors from '../../components/PlantFormSelectors.vue';
import HardwareAssignments from '../../components/HardwareAssignments.vue';
import { documentsApi } from '../../api/documents';
import documentEn from '../../locales/en/documents.json';
import documentFr from '../../locales/fr/documents.json';
import { ApiError } from '../../api/auth';
import { queryString, useRecordQuery } from '../../lib/route-query';
import { locationsApi } from '../../api/locations';
import type { LocationContext } from '../../api/types';
import type { Strain } from '../../api/strains';
import { plantsApi, type Plant, type PlantEvent, type PlantAttachment, type MaintenanceType } from '../../api/plants';
import en from '../../locales/en/plants.json';
import fr from '../../locales/fr/plants.json';
import catalogEn from '../../locales/en/catalog.json';
import catalogFr from '../../locales/fr/catalog.json';
const PlantChannelDialog = defineAsyncComponent(() => import('../../components/PlantChannelDialog.vue'));
const channelTarget = ref<Pick<Plant, 'id' | 'name'> | null>(null);
const TrichomeLab = defineAsyncComponent(() => import('./TrichomeLab.vue'));
const showTrichomes = ref(false);
const pageSize = useCollectionPageSize('plants');
const vRememberDisclosure = useRememberDisclosure('PlantRegistry');
const sort = useCollectionSort('plants', sortOptions.plants);
const props = defineProps<{ siblings?: readonly { id: string }[]; embedded?: boolean; canManage: boolean; detailOnly?: boolean; initialPlantId?: string | null; initialAction?: 'maintenance' | 'edit' | 'create' | 'watering' | 'stage' | null; expectedAction?: string; initialLocation?: LocationContext | null; initialStrain?: Pick<Strain, 'id' | 'name'> | null }>();
const emit = defineEmits<{ close: []; changed: []; created: [plant: Plant, count: number]; accessLost: [cause: ApiError] }>();
const { t, te, locale, mergeLocaleMessage } = useI18n({ useScope: 'global' });
const feedback = useFeedback();
registerModuleMessages(mergeLocaleMessage, { en: { plants: en, catalog: catalogEn, documents: documentEn }, fr: { plants: fr, catalog: catalogFr, documents: documentFr } });
const { selected: batchSelection, select: toggleBatch, selectedIds: batchIds } = useRowSelection();
const actionOnly = computed(() => props.detailOnly && !!props.initialAction);
async function closeEdit() { if (!await unsaved.confirmDiscard()) return; formOpen.value = false; if (actionOnly.value) emit('close'); }
const quickActionHeading = computed(() => {
 switch (props.initialAction) {
  case 'create': return { icon: 'leaf', title: t('plants.createTitle') };
  case 'edit': return { icon: 'edit', title: t('plants.editTitle') };
  case 'watering': return { icon: 'water', title: t('plants.watering.record') };
  case 'stage': return { icon: 'calendar', title: t('plants.confirmAction') };
  default: return { icon: 'scissors', title: t('plants.maintenance.record') };
 }
});
async function loadQuickAction() {
 if (props.initialAction === 'create') {
  if (props.canManage) edit(); else error.value = 'plants.errors.actionUnavailable';
  return;
 }
 if (!props.initialPlantId || !props.initialAction) return;
 const current = ++sequence; loading.value = true; error.value = '';
 formOpen.value = false; maintenanceFor.value = null;
 try {
  const plant = await plantsApi.get(props.initialPlantId);
  if (!alive || current !== sequence) return;
  loading.value = false;
  if (!plant.canManage) { error.value = 'plants.errors.actionUnavailable'; return; }
  switch (props.initialAction) {
   case 'edit': return edit(plant);
   case 'maintenance':
    if (canRecordMaintenance(plant.phase)) return openMaintenance(plant);
    break;
   case 'watering':
    if (plant.watering.status !== 'unavailable' && plant.watering.need?.needed) return openWatering(plant);
    break;
   case 'stage':
    if (plant.isOverdue && plant.nextAction && plant.nextAction === props.expectedAction && availablePlantActions(plant).some(action => action.id === plant.nextAction)) return openAction(plant);
    break;
  }
  error.value = 'plants.errors.actionUnavailable';
 } catch (cause) { if (alive && current === sequence) failure(cause); }
 finally { if (current === sequence) loading.value = false; }
}
const recordRoute = useRecordQuery('plant'); const router = useRouter();
const listLocation = ref<LocationContext | null>(null);
const rows = ref<Plant[]>([]); const search = ref(''); const phase = ref('');
const status = ref('active');
function syncPhaseFilter() {
 if (phase.value === 'maturation') status.value = 'all';
}
function syncStatusFilter() {
 if (status.value !== 'all' && phase.value === 'maturation') phase.value = '';
}
const { traits, traitFields, traitChips, resetTraits } = useStrainFilters();
const page = ref(1); const lastPage = ref(1); const total = ref(0); const loading = ref(false); const saving = ref(false);
const error = ref(''); const notice = ref('');
const {
 formOpen, editing, form, location, strain, summarySensorIds, linkedDevices, locationPending,
 cuttingSource, strainLocked, insufficientSeeds, editableDurations,
 editorTab, durationDays, originalDurations, recordValidation, strainChanged, editDirty, revealRecordErrors, startEdit, markLocationChosen,
 validatedInput, persist,
} = usePlantEditor(() => props.initialLocation ?? listLocation.value);
const detailOpen = ref(false); const detailId = ref('');
const deleting = ref(false);
const containerTarget = ref<Plant | null>(null);
const selected = ref<Plant | null>(null); const events = ref<PlantEvent[]>([]); const historyPage = ref(1); const historyLast = ref(1);
const historyTotal = ref(0);
const historySection = ref<HTMLDetailsElement>();
watch(() => selected.value?.id, () => { showTrichomes.value = false; });
const hardware = computed(() => {
 const groups = new Map<string, { id: string; device?: Plant['devices'][number]; readings: Plant['measurements'] }>();
 const plant = selected.value;
 if (!plant) return [];
 const devices = new Map((plant.devices ?? []).map(device => [device.id, device]));
 for (const reading of plantDetailReadings(plant)) {
  const id = reading.device.id;
  const group = groups.get(id);
  if (group) group.readings.push(reading);
  else groups.set(id, { id, device: devices.get(id), readings: [reading] });
 }
 for (const [id, device] of devices) {
  if (!groups.has(id)) groups.set(id, { id, device, readings: [] });
 }
 return Array.from(groups.values());
});
const selectedDurations = computed(() => {
 const plant = selected.value;
 if (!plant) return [];
 const order = new Map(plantPhases.value.map((key, index) => [key, index]));
 order.set('flush', order.size + 1);
 const durations: Record<string, number | null> = { ...plant.durationSnapshot.durations };
 if (plant.isMother && 'growth' in durations) durations.growth = null;
 if (!plant.isCutting || !order.has('cutting')) delete durations.cutting;
 else if (order.has('cutting')) durations.cutting ??= null;
 return Object.entries(durations)
  .sort(([a], [b]) => (order.get(a) ?? plantPhases.value.length) - (order.get(b) ?? plantPhases.value.length));
});
const canCreateCutting = computed(() => selected.value?.phase === 'growth' && plantPhases.value.includes('growth') && plantPhases.value.includes('cutting'));
const selectedStageDelay = computed(() => selected.value ? stageDelay(selected.value)?.level : undefined);
const { label: selectedAge } = usePlantAge(() => selected.value);
const actionTab = ref('action');
const actionFor = ref<Plant | null>(null); const actionForm = reactive({ comment: '', occurredAt: '', harvestWeight: '' as string | number });
const wateringFor = ref<Plant | null>(null); const wateringForm = reactive({ choice: '', comment: '', occurredAt: '' });
const actionInventoryDraft = ref(emptyInventoryDraft());
const actionInventoryFields = ref<InstanceType<typeof PlantInventoryFields> | null>(null);
const fertilizerDraft = ref(emptyInventoryDraft());
const fertilizerFields = ref<InstanceType<typeof PlantInventoryFields> | null>(null);
const maintenanceFor = ref<Plant | null>(null); const maintenanceForm = reactive({ type: '' as MaintenanceType | '', customType: '', comment: '', occurredAt: '' });
const attachmentFiles = ref<PlantAttachment[]>([]); const attachmentBusy = ref(false); const attachmentPending = ref(false);
const busy = computed(() => saving.value || attachmentBusy.value);
const activeCareForm = computed(() => actionFor.value ? actionForm : wateringFor.value ? { ...wateringForm, choice: wateringForm.choice === defaultWateringChoice(wateringFor.value) ? '' : wateringForm.choice } : maintenanceFor.value ? { ...maintenanceForm, customType: maintenanceForm.type === '__new__' ? maintenanceForm.customType : '' } : null);
const inventoryChanged = ref(false);
const careDirty = computed(() => !!activeCareForm.value && (hasCareDraft(activeCareForm.value, attachmentFiles.value) || inventoryChanged.value || busy.value || attachmentPending.value));
const dirty = computed(() => editDirty.value || careDirty.value);
const unsaved = useUnsavedChanges(dirty, busy, { onNavigate: () => { formOpen.value = false; actionFor.value = null; wateringFor.value = null; maintenanceFor.value = null; if (props.detailOnly && props.initialAction) emit('close'); } });
function clearAttachments() { attachmentFiles.value = []; attachmentPending.value = false; }
const savedMaintenanceTypes = ref<string[]>([]);
const chosenMaintenanceType = computed(() => (maintenanceForm.type === '__new__' ? maintenanceForm.customType : maintenanceForm.type.startsWith('saved:') ? maintenanceForm.type.slice(6) : maintenanceForm.type).trim());
const careValidation = usePlantCareValidation(() => ({
 ...(actionFor.value ? actionForm : wateringFor.value ? wateringForm : { ...maintenanceForm, type: chosenMaintenanceType.value }),
 documentIds: attachmentFiles.value.map(row => row.id),
}), () => ({
 occurred_at: `plant-${actionFor.value ? 'action' : wateringFor.value ? 'watering' : 'maintenance'}-date`,
 ...(actionFor.value ? { harvest_weight_grams: 'plant-harvest-weight' } : wateringFor.value ? { with_products: 'plant-watering-choice' } : { type: maintenanceForm.type === '__new__' ? 'plant-maintenance-custom-type' : 'plant-maintenance-type' }),
 comment: `plant-${actionFor.value ? 'action' : wateringFor.value ? 'watering' : 'maintenance'}-comment`, document_ids: 'plant-care-attachments',
}), () => !!actionFor.value?.nextAction && !!actionDefinition(actionFor.value.nextAction)?.requires_harvest_weight, field => { actionTab.value = plantActionTab(field); });
async function closeCare() { if (busy.value || !await unsaved.confirmDiscard()) return; closeEntry(); if (actionOnly.value) emit('close'); }
function closeEntry() { if (busy.value) return; containerTarget.value = null; actionFor.value = null; wateringFor.value = null; maintenanceFor.value = null; clearAttachments(); }
let alive = true;
let careRequestId = ''; let sequence = 0; let interval: ReturnType<typeof setInterval> | undefined;
const uploadedPhoto = ref(false);
function date(value: string | null) { return value ? formatDateTime(value, locale.value) : t('plants.indefinite'); }
function failure(cause: unknown) {
 if (formOpen.value) {
  recordValidation.capture(cause); revealRecordErrors();
  if (cause instanceof ApiError) {
   const field = { 'plants.errors.timeInvalid': 'started_at', 'plants.errors.deviceUnavailable': 'device_ids', 'plants.errors.strainUnavailable': 'strain_id' }[cause.code];
   if (field) { recordValidation.set(field); revealRecordErrors(); void recordValidation.focus(); }
  }
 }
 if (activeCareForm.value) careValidation.capture(cause);
 const code = cause instanceof ApiError ? Object.values(cause.fields).flat()[0] ?? cause.code : '';
 error.value = /^(plants|auth|documents|inventory)\.(errors|validation|stock|containers)\.[A-Za-z]+$/.test(code) && te(code) ? code : 'auth.errors.requestFailed';
 if (cause instanceof ApiError && cause.status === 422 && cause.code === 'auth.errors.validationFailed') { const code = cause.fields.file?.[0]; error.value = code && /^documents\.(errors|validation|stock|containers)\.[A-Za-z]+$/.test(code) && te(code) ? code : 'plants.validation.invalid'; }
 if (cause instanceof ApiError && (cause.status === 401 || cause.status === 403)) { rows.value = []; detailOpen.value = false; selected.value = null; events.value = []; formOpen.value = false; actionFor.value = null; wateringFor.value = null; maintenanceFor.value = null; clearAttachments(); emit('accessLost', cause); }
}
async function load(target = 1, preserveRows = false) {
 if (props.detailOnly) return;
 if (busy.value || formOpen.value || activeCareForm.value) return;
 const current = ++sequence; closeEntry(); loading.value = true; error.value = ''; if (!preserveRows) rows.value = [];
 const fetchPage = (number: number) => plantsApi.list(
  search.value.trim(), number, status.value, phase.value, sort.value, pageSize.value, listLocation.value, traits,
 );
 try {
  let result = await fetchPage(target);
  if (current !== sequence) return;
  if (target > result.meta.last_page) result = await fetchPage(Math.max(1, result.meta.last_page));
  if (current !== sequence) return;
  rows.value = result.data;
  page.value = result.meta.current_page;
  lastPage.value = result.meta.last_page;
  total.value = result.meta.total;
 }
 catch (cause) { if (current === sequence) failure(cause); }
 finally { if (current === sequence) loading.value = false; }
}
async function reload() { if (!await unsaved.confirmDiscard()) return; if (actionOnly.value) { await loadQuickAction(); return; } const target = selected.value?.id ?? props.initialPlantId; detailOpen.value = false; maintenanceFor.value = null; wateringFor.value = null; selected.value = null; events.value = []; actionFor.value = null; formOpen.value = false; if (props.detailOnly && target) await detail({ id: target }); else await load(page.value); }
async function edit(plant: Plant | null = null, options: { source?: Plant; tab?: 'durations' } = {}) {
 if (busy.value || loading.value || !await unsaved.confirmDiscard()) return;
 closeEntry();
 startEdit(plant, props.initialStrain ?? null, options.source);
 editorTab.value = options.tab ?? 'general';
 if (!plant && !options.source) { selected.value = null; detailOpen.value = false; }
 error.value = ''; notice.value = '';
}
async function save() {
 if (busy.value || loading.value || locationPending.value) return;
 error.value = ''; notice.value = '';
 const input = validatedInput();
 if (!input) { error.value = 'plants.validation.invalid'; return; }
 saving.value = true; const current = sequence;
 try {
  const result = await persist(input);
  if (current !== sequence) return;
  if (actionOnly.value) { if (editing.value) feedback.success(t('plants.updated')); if (!editing.value) emit('created', result, form.quantity); emit('changed'); emit('close'); return; }
  formOpen.value = false; saving.value = false;
  if (!editing.value && !cuttingSource.value) { status.value = result.phase === 'planned' ? 'planned' : 'active'; phase.value = ''; }
  if (!editing.value && form.quantity > 1) feedback.success(t('plants.batchCreated', { count: form.quantity }));
  else notice.value = editing.value ? 'plants.updated' : 'plants.created';
  await load(editing.value || cuttingSource.value ? page.value : 1);
  if (detailOpen.value) await detail(result);
  emit('changed');
 } catch (cause) { if (current === sequence) failure(cause); }
 finally { saving.value = false; }
}
async function refreshAfterEvent(message: string, target: number) {
 const id = selected.value?.id;
 feedback.success(t(message));
 await load(page.value, true);
 if (id && selected.value?.id === id && detailOpen.value) await detail({ id }, target, false);
 emit('changed');
}
function correctionSaved(removed: boolean) {
 return refreshAfterEvent(removed ? 'plants.correction.removed' : 'plants.correction.saved',
  removed && events.value.length === 1 ? Math.max(1, historyPage.value - 1) : historyPage.value);
}
function containerSaved(updated: Plant) {
 containerTarget.value = null;
 if (selected.value?.id !== updated.id) return;
 selected.value = updated;
 return refreshAfterEvent('plants.events.container_changed', 1);
}
async function detail(plant: Pick<Plant, 'id'>, target = selected.value?.id === plant.id ? historyPage.value : 1, syncRoute = true) {
 if (busy.value) return;
 detailId.value = plant.id;
 if (syncRoute && !props.detailOnly) void recordRoute.open(plant.id);
 const current = ++sequence; closeEntry(); loading.value = true; detailOpen.value = true; error.value = ''; if (selected.value?.id !== plant.id) { events.value = []; selected.value = null; } formOpen.value = false;
 try {
  const [record, history] = await Promise.all([plantsApi.get(plant.id), plantsApi.events(plant.id, target)]);
  if (current !== sequence) return;
  selected.value = record; events.value = history.data; historyPage.value = history.meta.current_page; historyLast.value = history.meta.last_page; historyTotal.value = history.meta.total;
 } catch (cause) { if (current === sequence) failure(cause); }
 finally { if (current === sequence) loading.value = false; }
}
function closeDetail(syncRoute = true) {
 if (busy.value) return;
 deleting.value = false;
 const id = selected.value?.id;
 formOpen.value = false; detailId.value = ''; sequence++; loading.value = false; detailOpen.value = false; selected.value = null; events.value = []; error.value = ''; notice.value = ''; closeEntry();
 if (syncRoute && !props.detailOnly) void recordRoute.close();
 if (props.detailOnly) emit('close');
 else if (id) recordRoute.restoreFocus(id);
}
async function startCare() {
 if (!await unsaved.confirmDiscard()) return false;
 closeEntry();
 careValidation.clear();
 actionTab.value = 'action';
 inventoryChanged.value = false;
 careRequestId = crypto.randomUUID();
 error.value = ''; notice.value = '';
 return true;
}
async function openAction(plant: Plant, action = plant.nextAction) {
 if (!await startCare()) return;
 actionFor.value = { ...plant, nextAction: action };
 actionInventoryDraft.value = emptyInventoryDraft();
 Object.assign(actionForm, { comment: '', occurredAt: '', harvestWeight: '' });
 formOpen.value = false;
}
async function openWatering(plant: Plant) {
 if (!await startCare()) return;
 wateringFor.value = { ...plant };
 fertilizerDraft.value = emptyInventoryDraft();
 Object.assign(wateringForm, { choice: defaultWateringChoice(plant), comment: '', occurredAt: '' });
}
async function openMaintenance(plant: Plant) {
 if (!plant.canManage || !canRecordMaintenance(plant.phase) || !await startCare()) return;
 maintenanceFor.value = { ...plant };
 Object.assign(maintenanceForm, { type: '', customType: '', comment: '', occurredAt: '' });
 const target = maintenanceFor.value;
 try { const result = await plantsApi.maintenanceTypes(); if (maintenanceFor.value === target) savedMaintenanceTypes.value = result; }
 catch (cause) { if (maintenanceFor.value === target) failure(cause); }
}
function iso(value: string) { return value ? instanceDate(value).toISOString() : null; }
async function submitCare(message: string, send: (attachments: string[]) => Promise<Plant>, started = false) {
 if (attachmentPending.value || busy.value || loading.value) return;
 if (!careValidation.validate()) { error.value = 'plants.validation.invalid'; return; }
 const current = sequence;
 saving.value = true;
 error.value = '';
 try {
  const result = await send(attachmentFiles.value.map(row => row.id));
  if (current !== sequence) return;
  saving.value = false;
  closeEntry();
  if (actionOnly.value) {
   feedback.success(t(message));
   emit('changed'); emit('close');
   return;
  }
  notice.value = message;
  if (started) { status.value = 'active'; phase.value = ''; }
  await load(started ? 1 : page.value);
  if (detailOpen.value) await detail(result);
  emit('changed');
 } catch (cause) { if (current === sequence) failure(cause); }
 finally { saving.value = false; }
}
function recordAction() {
 const plant = actionFor.value;
 const action = plant?.nextAction;
 if (!plant || !action || attachmentPending.value) return;
 if (actionInventoryFields.value && !actionInventoryFields.value.validate()) { actionTab.value = 'inventory'; return; }
 return submitCare('plants.actionSaved', ids => plantsApi.action(
  plant, action, careRequestId, actionForm.comment || null, iso(actionForm.occurredAt), ids,
  actionDefinition(action)?.requires_harvest_weight ? actionForm.harvestWeight : undefined,
  substratePayload(actionInventoryDraft.value), containerPayload(actionInventoryDraft.value),
 ), plant.phase === 'planned' && status.value === 'planned');
}
function recordWatering() {
 const plant = wateringFor.value;
 if (!plant || attachmentPending.value || fertilizerFields.value?.loading || busy.value || loading.value) return;
 if (!fertilizerFields.value?.validate()) { actionTab.value = 'action'; return; }
 const withProducts = wateringForm.choice === 'with';
 return submitCare('plants.watering.saved', ids => plantsApi.water(
  plant, withProducts, careRequestId, wateringForm.comment || null, iso(wateringForm.occurredAt), ids,
  fertilizerPayload(fertilizerDraft.value, withProducts),
 ));
}
function recordMaintenance() {
 const plant = maintenanceFor.value;
 if (!plant) return;
 return submitCare('plants.maintenance.saved', ids => plantsApi.maintain(
  plant, chosenMaintenanceType.value, careRequestId, maintenanceForm.comment || null, iso(maintenanceForm.occurredAt), ids,
 ));
}
async function downloadAttachment(document: PlantAttachment) {
 try { await documentsApi.download(document); } catch (cause) { failure(cause); }
}
async function setPhoto(id: string | null) {
 if (!selected.value || busy.value || loading.value) return;
 const target = selected.value; const current = sequence; saving.value = true; error.value = ''; notice.value = '';
 try {
  const result = await plantsApi.photo(target, id); if (current !== sequence) return;
  rows.value = rows.value.map(row => row.id === result.id ? result : row);
  saving.value = false; uploadedPhoto.value = false; notice.value = 'plants.photoSaved'; if (detailOpen.value) await detail(result); emit('changed');
 } catch (cause) { if (current === sequence) failure(cause); }
 finally { saving.value = false; }
}
async function uploadPhoto(file: File, disk?: string): Promise<boolean> {
 if (!file || !selected.value || busy.value || loading.value) return false;
 const target = selected.value; const current = sequence; saving.value = true; error.value = ''; notice.value = ''; uploadedPhoto.value = false;
 try {
  const document = await photosApi.upload(file, target.name, target.location, disk); if (current !== sequence) return false;
  uploadedPhoto.value = true;
  const result = await plantsApi.photo(target, document.id); if (current !== sequence) return false;
  rows.value = rows.value.map(row => row.id === result.id ? result : row);
  saving.value = false; uploadedPhoto.value = false; notice.value = 'plants.photoSaved'; if (detailOpen.value) await detail(result); emit('changed'); return true;
 } catch (cause) { if (current === sequence) failure(cause); return false; }
 finally { saving.value = false; }
}
async function deleteRecord() {
 if (!selected.value || busy.value) return;
 const target = selected.value; saving.value = true; error.value = '';
 try {
  await plantsApi.remove(target);
  if (!alive) return;
  feedback.success(t('plants.deleted'));
  saving.value = false; deleting.value = false; closeDetail(); emit('changed'); if (!props.detailOnly) await load(rows.value.length === 1 ? Math.max(1, page.value - 1) : page.value);
  notice.value = '';
 } catch (cause) { if (alive) failure(cause); }
 finally { saving.value = false; }
}
onMounted(() => { void (async () => {
 if (actionOnly.value) { await loadQuickAction(); return; }
 if (!props.detailOnly) {
  const id = queryString(recordRoute.route.query.location); const type = queryString(recordRoute.route.query.locationType);
  if (id || type) {
   try { listLocation.value = (await locationsApi.context(type, id)).context; }
   catch (cause) { failure(cause); return; }
   if (!alive) return;
   if (!listLocation.value) { error.value = 'plants.validation.invalid'; return; }
  }
  await load(page.value);
 }
 const initialId = props.initialPlantId || (!props.detailOnly && queryString(recordRoute.route.query.plant));
 if (alive && initialId) await detail({ id: initialId }, historyPage.value, false);
})(); interval = setInterval(() => { if (!document.hidden && !loading.value && !busy.value && !maintenanceFor.value && !formOpen.value && !actionFor.value && !wateringFor.value) { if (deleting.value || channelTarget.value || containerTarget.value) return; if (selected.value) void detail(selected.value, historyPage.value); else if (!props.detailOnly) void load(page.value); } }, 60_000); });
watch(() => recordRoute.route.query.plant, value => {
 if (props.detailOnly && (!props.siblings || props.initialAction)) return;
 const id = queryString(value);
 if (id && (detailId.value !== id || !detailOpen.value)) {
  notice.value = '';
  void detail({ id }, 1, false);
 }
 else if (!id && detailOpen.value && !props.detailOnly) closeDetail(false);
});
onUnmounted(() => { alive = false; sequence++; if (interval) clearInterval(interval); });
const dialogId = useId();
function resetFilters() {
 search.value = ''; status.value = 'active'; resetTraits(); phase.value = ''; sort.value = 'name_asc'; listLocation.value = null;
 void router.replace({ path: recordRoute.route.path, query: { ...recordRoute.route.query, q: '', phase: '', sort: 'name_asc', status: 'active', page: '1', triploid: undefined, f1: undefined, seed_type: undefined, location: undefined, locationType: undefined } });
}
const collectionQuery = useCollectionQuery({ paths: ['/plants'], enabled: () => !props.detailOnly, fields: { q: queryField.text(search), ...traitFields, status: queryField.choice(status, ['active', 'planned', 'archived', 'all']), phase: queryField.text(phase, 64), sort: queryField.choice(sort, sortOptions.plants) }, page, pageSize, load: target => { selected.value = null; return load(target); } });
const applyFilters = collectionQuery.apply;
const historyQuery = useCollectionQuery({ prefix: 'plantHistory.', fields: {}, page: historyPage, enabled: () => !props.initialAction, load: async target => {
 if (!selected.value || (recordRoute.route.query.plant && selected.value.id !== recordRoute.route.query.plant)) return;
 const id = selected.value.id;
 await detail(selected.value, target, false);
 await nextTick();
 if (selected.value?.id === id && historySection.value?.open) historySection.value.scrollIntoView({ block: 'start' });
} });


const selectionHeader = ref<HTMLElement | null>(null);
const filterChips = computed(() => {
 const chips = [];
 if (status.value !== 'active') chips.push({
  label: t(status.value === 'planned' ? 'plants.phases.planned' : `plants.${status.value}`),
  clear: () => { status.value = 'active'; syncStatusFilter(); },
 });
 if (phase.value) chips.push({ label: phaseLabel(phase.value, t), clear: () => { phase.value = ''; } });
 return [...chips, ...traitChips.value];
});
</script>

<template><DiscardChangesDialog v-if="unsaved.pending.value" @decision="unsaved.finish" />
 <ConfirmRecordDeletion v-if="deleting && selected" :name="plantTitle(selected)" :reference="selected.givenName === null ? selected.id : undefined" :message="t('plants.deleteHelp')" :busy="busy" :error="error ? t(error) : ''" @cancel="deleting = false; error = ''" @confirm="deleteRecord" />
 <Card class="plant-card" :class="{ 'detail-only': detailOnly }"><template v-if="!detailOnly" #header><div class="card-heading-block"><div class="page-heading"><div class="plant-heading"><PageTitle icon="leaf">{{ t('plants.title') }}</PageTitle></div><div v-if="!detailOnly" ref="selectionHeader" class="page-actions"><Button v-if="!embedded" :aria-label="t('plants.back')" type="default" :disabled="busy" @click="emit('close')" :title="t('plants.back')" class="list-action-button"><template #icon><AppIcon name="arrowLeft" /></template></Button><ListActionButton icon="refresh" v-if="!formOpen && !actionFor && !wateringFor && !maintenanceFor" :label="t('plants.reload')" severity="secondary" :disabled="busy || loading" @click="reload" /><CollectionViewToggle preference-key="plants" :disabled="busy || loading" /><Button v-if="props.canManage" :aria-label="t('plants.add')" :disabled="busy || loading" @click="edit()" data-action-icon="plus" :title="t('plants.add')" class="list-action-button" type="primary"><template #icon><AppIcon name="plus" /></template></Button></div></div><div class="card-subtitle">{{ t('plants.description') }}</div></div></template>

  <template #default><Message v-if="error && !actionOnly && !detailOpen && !(formOpen || actionFor || wateringFor || maintenanceFor)" closable type="error" role="alert">{{ t(error) }}</Message><Message v-if="uploadedPhoto && !detailOpen" closable type="info">{{ t('plants.photoUploadRetained') }}</Message><Message v-if="notice && !detailOpen" closable type="success" role="status">{{ t(notice) }}</Message>

   <p v-if="!detailOnly && listLocation" class="plant-location-scope"><AppIcon name="location" /><span>{{ [listLocation.site.name, listLocation.room?.name, listLocation.zone?.name].filter(Boolean).join(' / ') }}</span></p>
   <form v-if="!detailOnly" class="plant-toolbar search-filters" @submit.prevent="applyFilters"><div class="filter-primary"><div class="field filter-field"><label for="plant-search">{{ t('plants.search') }}</label><InputText placeholder="" v-model:value="search" maxlength="120" :disabled="busy" :input-props="{ 'id': 'plant-search' }"></InputText></div>
     <SortSelect v-model="sort" :options="sortOptions.plants" /></div>
    <FilterPanel scope="plants" :chips="filterChips" :disabled="busy"><div class="field filter-field"><label for="plant-status">{{ t('plants.status') }}</label><select v-app-select="{ filter: $t('selectControl.filter'), empty: $t('selectControl.empty') }" id="plant-status" v-model="status" :disabled="busy" @change="syncStatusFilter"><option value="active">{{ t('plants.active') }}</option><option value="planned">{{ t('plants.phases.planned') }}</option><option value="archived">{{ t('plants.archived') }}</option><option value="all">{{ t('plants.all') }}</option></select></div>
     <div class="field filter-field"><label for="plant-phase">{{ t('plants.phase') }}</label><div class="phase-select"><PlantPhaseIcon v-if="phase" :phase="phase" /><select v-app-select="{ filter: $t('selectControl.filter'), empty: $t('selectControl.empty') }" id="plant-phase" v-model="phase" :disabled="busy" @change="syncPhaseFilter"><option value="">{{ t('plants.allPhases') }}</option><option v-for="value in plantPhases" :key="value" :value="value">{{ phaseLabel(value, t) }}</option></select></div></div>
     <StrainTraitFilters prefix="plant" v-model:triploid="traits.triploid" v-model:f1="traits.f1" v-model:seed-type="traits.seedType" :disabled="busy" /></FilterPanel>
    <ResetFilters @reset="resetFilters" /></form>
   <FormDialog v-if="actionOnly && !formOpen && !maintenanceFor && !actionFor && !wateringFor" size="compact" :icon="quickActionHeading.icon" :visible="true" :title="quickActionHeading.title" :close-label="t('plants.cancel')" :error="error ? t(error) : ''" @update:visible="!$event && emit('close')"><p v-if="loading" role="status">{{ t('plants.loading') }}</p><Button v-else-if="error" :aria-label="t('plants.reload')" @click="loadQuickAction" type="primary"><template #icon><AppIcon name="refresh" /></template><span>{{ t('actions.refresh') }}</span></Button></FormDialog>
   <FormDialog :icon="cuttingSource ? 'sprout' : 'leaf'" v-if="formOpen" :visible="true" :title="t(editing ? 'plants.editTitle' : cuttingSource ? 'plants.propagation.create' : 'plants.createTitle')" :close-label="t('plants.cancel')" :busy="busy" :error="error ? t(error) : ''" @update:visible="!$event && closeEdit()"><template #feedback><Button v-if="error === 'plants.errors.conflict'" :aria-label="t('plants.reload')" type="default" :disabled="busy || loading" @click="reload"><template #icon><AppIcon name="refresh" /></template><span>{{ t('actions.refresh') }}</span></Button></template>
<form :id="`${dialogId}-0`" class="dialog-form plant-panel" @submit.prevent="save" novalidate>
 <AppTabs v-model:value="editorTab" class="plant-editor-tabs" :aria-label="t('plants.editorTabs.label')">
  <NTabPane name="general" display-directive="show"><template #tab><AppIcon name="leaf" />{{ t('plants.editorTabs.general') }}</template><div class="plant-editor-panel">
<div v-if="cuttingSource" class="field">
 <PlantLabel :plant="cuttingSource" v-slot="{ title }"><strong>{{ t('plants.propagation.from', { name: title }) }}</strong></PlantLabel>
 <small>{{ t('plants.propagation.help', { stage: phaseLabel('cutting', t) }) }}</small>
</div>
<fieldset class="dialog-section"><legend>{{ t('modalSections.identity') }}</legend>
<div class="dialog-form-grid"><div class="field dialog-wide"><label for="plant-name">{{ t('plants.name') }}</label><InputText v-bind="recordValidation.attrs('name')" :status="!!recordValidation.fields.value.name ? 'error' : undefined" v-model:value="form.name" maxlength="120" :disabled="busy" :placeholder="t('plants.namePlaceholder')" :input-props="{ 'id': 'plant-name' }"></InputText><small>{{ t('plants.nameHelp') }}</small><small v-if="recordValidation.fields.value.name" id="plant-name-error" class="field-error" role="alert">{{ t(recordValidation.fields.value.name) }}</small></div>
<PlantFormSelectors :creating="!editing" :strain-locked="strainLocked" :strain-error="recordValidation.fields.value.strain_id" :location-error="recordValidation.fields.value.location" v-model:strain="strain" v-model:location="location" :disabled="busy" @update:location="markLocationChosen" @access-lost="failure" />
<small v-if="insufficientSeeds" class="field-error dialog-wide" role="alert">{{ t('plants.errors.seedStockEmpty') }}</small><div v-if="strainChanged" class="field dialog-wide"><label for="plant-strain-change-reason">{{ t('plants.strainChangeReason') }}</label><textarea id="plant-strain-change-reason" v-bind="recordValidation.attrs('strain_change_reason')" v-model="form.strainChangeReason" rows="3" maxlength="2000" :disabled="busy" required /><small>{{ t('plants.strainChangeHelp') }}</small><small v-if="recordValidation.fields.value.strain_change_reason" id="plant-strain-change-reason-error" class="field-error" role="alert">{{ t(recordValidation.fields.value.strain_change_reason) }}</small></div></div></fieldset>
<div v-if="!editing" class="dialog-form-grid">
 <div class="field">
  <label for="plant-quantity">{{ t(cuttingSource ? 'plants.propagation.quantity' : 'plants.batchQuantity') }}</label>
  <input id="plant-quantity" v-bind="recordValidation.attrs('quantity')" v-model.number="form.quantity" type="number" min="1" max="20" step="1" :disabled="busy" />
  <small v-if="recordValidation.fields.value.quantity" id="plant-quantity-error" class="field-error" role="alert">{{ t(recordValidation.fields.value.quantity) }}</small>
 </div>
 <div v-if="!form.planned" class="field">
  <label for="plant-started">{{ t(cuttingSource ? 'plants.propagation.startedAt' : 'plants.startedAt') }}</label>
  <input id="plant-started" v-bind="recordValidation.attrs('started_at')" v-model="form.startedAt" type="datetime-local" :disabled="busy" />
  <small>{{ t('plants.nowHelp') }}</small>
  <small v-if="recordValidation.fields.value.started_at" id="plant-started-error" class="field-error" role="alert">{{ t(recordValidation.fields.value.started_at) }}</small>
 </div>
 <AppSwitch v-if="!cuttingSource" class="dialog-wide" v-model="form.planned" :disabled="busy">{{ t('plants.planSowing') }}</AppSwitch>
</div>
<div v-if="editing?.phase === 'growth' && plantPhases.includes('cutting')" class="field">
 <AppSwitch id="plant-is-mother" v-model="form.isMother" :disabled="busy" aria-describedby="plant-mother-help">
  <template #icon><AppIcon name="leaf" /></template>
  {{ t('plants.propagation.mother') }}
 </AppSwitch>
 <small id="plant-mother-help">{{ t(editing?.isMother && !form.isMother ? 'plants.propagation.resumeHelp' : 'plants.propagation.motherHelp') }}</small>
</div>
  </div></NTabPane>
  <NTabPane v-if="editing && Object.keys(durationDays).length" name="durations" display-directive="show">
   <template #tab><AppIcon name="clock" />{{ t('catalog.durationsTitle') }}</template>
   <div id="plant-durations" tabindex="-1" class="plant-editor-panel" v-bind="recordValidation.attrs('duration_overrides')">
    <p class="duration-help">{{ t(form.isMother ? 'plants.propagation.motherHelp' : 'plants.durationHelp') }}</p>
    <div class="plant-duration-inputs">
     <div v-for="[stage] in editableDurations" :key="stage" class="field">
      <DurationInput :id="`plant-duration-${stage}`" v-model="durationDays[stage]" :phase="stage" :label="phaseLabel(stage, t)" :minimum="1" :disabled="saving" :inherited-days="originalDurations[stage]" />
      <button v-if="durationDays[stage] !== '' && durationDays[stage] !== originalDurations[stage]" type="button" class="duration-reset" :disabled="saving" :aria-label="t('plants.durationReset', { stage: phaseLabel(stage, t) })" @click="durationDays[stage] = ''">
       <AppIcon name="refresh" />{{ t('plants.durationOriginal', { duration: durationLabel(originalDurations[stage], t) }) }}
      </button>
     </div>
    </div>
    <small v-if="recordValidation.fields.value.duration_overrides" id="plant-durations-error" class="field-error" role="alert">{{ t(recordValidation.fields.value.duration_overrides) }}</small>
   </div>
  </NTabPane>
  <NTabPane name="hardware" display-directive="show"><template #tab><AppIcon name="device" />{{ t('plants.editorTabs.hardware') }}</template><div class="plant-editor-panel">
   <HardwareAssignments id="plant-devices-field" tabindex="-1" v-bind="recordValidation.attrs('device_ids')"
    v-model="linkedDevices" picker-id="plant-device-picker" :disabled="busy" :limit="100" @access-lost="failure">
    <small v-if="recordValidation.fields.value.device_ids" id="plant-devices-field-error" class="field-error" role="alert">{{ t(recordValidation.fields.value.device_ids) }}</small>
   </HardwareAssignments>
   <PlantChannelSelection :validation-error="recordValidation.fields.value.summary_sensor_ids" v-model="summarySensorIds" :devices="linkedDevices" :readings="editing?.measurements" :disabled="busy" />
  </div></NTabPane>
  <NTabPane name="notes" display-directive="show"><template #tab><AppIcon name="message" />{{ t('plants.editorTabs.notes') }}</template><div class="plant-editor-panel">
<div class="field dialog-wide"><label for="plant-notes">{{ t('plants.notes') }}</label><NotesEditor :invalid="!!recordValidation.fields.value.notes" :described-by="recordValidation.fields.value.notes ? 'plant-notes-error' : undefined" id="plant-notes" v-model="form.notes" :label="t('plants.notes')" :disabled="busy" /><small v-if="recordValidation.fields.value.notes" id="plant-notes-error" class="field-error" role="alert">{{ t(recordValidation.fields.value.notes) }}</small></div>
  </div></NTabPane>
 </AppTabs>
</form>
<template #footer><div class="dialog-actions"><Button :aria-label="t('plants.cancel')" type="default" :disabled="busy" @click="closeEdit"><template #icon><AppIcon name="close" /></template><span>{{ t('actions.cancel') }}</span></Button><Button :form="`${dialogId}-0`" attr-type="submit" :aria-label="editing ? t('plants.save') : t('actions.create')" :loading="busy" :disabled="locationPending || insufficientSeeds" type="primary"><template #icon><AppIcon name="save" /></template><span>{{ t(editing ? 'actions.save' : 'actions.create') }}</span></Button></div></template></FormDialog>
   <FormDialog size="compact" :icon="plantActionIcon(actionFor?.nextAction)" v-if="actionFor?.nextAction" :visible="true" :title="t('plants.actionTitle', { action: actionLabel(actionFor.nextAction, t) })" :close-label="t('plants.cancel')" :busy="busy" :error="error ? t(error) : ''" @update:visible="!$event && closeCare()"><template #feedback><Button v-if="error === 'plants.errors.conflict'" :aria-label="t('plants.reload')" type="default" :disabled="busy || loading" @click="reload"><template #icon><AppIcon name="refresh" /></template><span>{{ t('actions.refresh') }}</span></Button></template>
<form :id="`${dialogId}-1`" data-testid="lifecycle-form" class="dialog-form plant-panel" @submit.prevent="recordAction" novalidate><PlantActionIdentity :plant="actionFor" />
    <PlantActionTabs v-model="actionTab">
     <template #action>
      <PlantActionFields v-model:date="actionForm.occurredAt" v-model:weight="actionForm.harvestWeight"
       :requires-weight="actionDefinition(actionFor.nextAction)?.requires_harvest_weight" :disabled="busy"
       :date-error="careValidation.fields.value.occurred_at" :weight-error="careValidation.fields.value.harvest_weight_grams" />
     </template>
     <template v-if="actionFor.nextAction.startsWith('repot') || actionDefinition(actionFor.nextAction)?.substrates?.length || actionDefinition(actionFor.nextAction)?.container_inventory_item_id" #inventory>
        <PlantInventoryFields ref="actionInventoryFields" @dirty="inventoryChanged = $event" v-model="actionInventoryDraft" :plant="actionFor" :action="actionFor.nextAction" :enabled="true" :disabled="busy" @failure="failure" />
     </template>
     <template #comment>
      <div class="field"><label for="plant-action-comment">{{ t('plants.comment') }}</label><CommentField :validation-error="careValidation.fields.value.comment" id="plant-action-comment" v-model="actionForm.comment" :plant="actionFor" :action="{ ...actionForm, id: actionFor.nextAction ?? '', inventory: stockCommentContext(actionInventoryDraft, false) }" :attachments="attachmentFiles" :disabled="busy" @failure="failure" /></div>
     </template>
     <template #attachments>
      <PlantActionAttachments :validation-error="careValidation.fields.value.document_ids" v-model="attachmentFiles" :key="actionFor.id" :location="actionFor.location" :name="actionFor.name" :disabled="busy" @busy="attachmentBusy = $event" @pending="attachmentPending = $event" @failure="failure" />
     </template>
    </PlantActionTabs>
   </form>
<template #footer><div class="dialog-actions"><Button :aria-label="t('actions.cancel')" type="default" :disabled="busy" @click="closeCare"><template #icon><AppIcon name="close" /></template><span>{{ t('actions.cancel') }}</span></Button><Button :form="`${dialogId}-1`" attr-type="submit" :aria-label="t('plants.confirmAction')" :disabled="attachmentPending || busy" :loading="busy" type="primary"><template #icon><AppIcon name="check" /></template><span>{{ t('actions.record') }}</span></Button></div></template></FormDialog>
   <FormDialog size="compact" icon="water" v-if="wateringFor" :visible="true" :title="t('plants.watering.forPlant', { name: plantTitle(wateringFor) })" :reference="wateringFor.givenName === null ? wateringFor.id : undefined" :close-label="t('plants.cancel')" :busy="busy" :error="error ? t(error) : ''" @update:visible="!$event && closeCare()"><template #feedback><Button v-if="error === 'plants.errors.conflict'" :aria-label="t('plants.reload')" type="default" :disabled="busy || loading" @click="reload"><template #icon><AppIcon name="refresh" /></template><span>{{ t('actions.refresh') }}</span></Button></template>
<form :id="`${dialogId}-2`" data-testid="watering-form" class="dialog-form plant-panel" @submit.prevent="recordWatering" novalidate>
    <PlantActionTabs v-model="actionTab">
     <template #action>
      <div class="dialog-form">
      <Message v-if="wateringFor.watering.status === 'flush'" type="warning" closable>{{ t('plants.watering.flushHelp') }}</Message>
    <div class="dialog-form-grid"><div class="field"><label for="plant-watering-choice">{{ t('plants.watering.choice') }}</label><select id="plant-watering-choice" v-bind="careValidation.attrs('with_products')" v-model="wateringForm.choice" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }" :disabled="busy" required><option value="" disabled>{{ t('plants.watering.choose') }}</option><option value="with">{{ t('plants.watering.with') }}</option><option value="without">{{ t('plants.watering.without') }}</option></select><small v-if="careValidation.fields.value.with_products" id="plant-watering-choice-error" class="field-error" role="alert">{{ t(careValidation.fields.value.with_products) }}</small></div>
<div class="field"><label for="plant-watering-date">{{ t('plants.watering.occurredAt') }}</label><input id="plant-watering-date" v-bind="careValidation.attrs('occurred_at')" v-model="wateringForm.occurredAt" type="datetime-local" :disabled="busy" /><small>{{ t('plants.nowHelp') }}</small><small v-if="careValidation.fields.value.occurred_at" id="plant-watering-date-error" class="field-error" role="alert">{{ t(careValidation.fields.value.occurred_at) }}</small></div></div>
<PlantInventoryFields ref="fertilizerFields" v-model="fertilizerDraft" :plant="wateringFor" :at="wateringForm.occurredAt" :enabled="!!wateringForm.choice" :with-fertilizer="wateringForm.choice === 'with'" :disabled="busy" @failure="failure" />
      </div>
     </template>
     <template #comment>
      <div class="field"><label for="plant-watering-comment">{{ t('plants.comment') }}</label><CommentField :validation-error="careValidation.fields.value.comment" id="plant-watering-comment" v-model="wateringForm.comment" :plant="wateringFor" :action="{ ...wateringForm, kind: 'watered', inventory: stockCommentContext(fertilizerDraft, true, wateringForm.choice === 'with') }" :attachments="attachmentFiles" :disabled="busy" @failure="failure" /></div>
     </template>
     <template #attachments>
      <PlantActionAttachments :validation-error="careValidation.fields.value.document_ids" v-model="attachmentFiles" :key="wateringFor.id" :location="wateringFor.location" :name="wateringFor.name" :disabled="busy" @busy="attachmentBusy = $event" @pending="attachmentPending = $event" @failure="failure" />
     </template>
    </PlantActionTabs>
   </form>
<template #footer><div class="dialog-actions"><Button :aria-label="t('plants.watering.cancel')" type="default" :disabled="busy" @click="closeCare"><template #icon><AppIcon name="close" /></template><span>{{ t('actions.cancel') }}</span></Button><Button :form="`${dialogId}-2`" attr-type="submit" :aria-label="t('plants.watering.confirm')" :loading="busy" :disabled="!wateringForm.choice || busy || loading || attachmentPending || fertilizerFields?.loading" type="primary"><template #icon><AppIcon name="water" /></template><span>{{ t('actions.record') }}</span></Button></div></template></FormDialog>
   <FormDialog size="compact" icon="scissors" v-if="maintenanceFor" :visible="true" :title="t('plants.maintenance.forPlant', { name: plantTitle(maintenanceFor) })" :reference="maintenanceFor.givenName === null ? maintenanceFor.id : undefined" :close-label="t('plants.cancel')" :busy="busy" :error="error ? t(error) : ''" @update:visible="!$event && closeCare()"><template #feedback><Button v-if="error === 'plants.errors.conflict'" :aria-label="t('plants.reload')" type="default" :disabled="busy || loading" @click="reload"><template #icon><AppIcon name="refresh" /></template><span>{{ t('actions.refresh') }}</span></Button></template>
<form :id="`${dialogId}-3`" data-testid="maintenance-form" class="dialog-form plant-panel" @submit.prevent="recordMaintenance" novalidate>
    <PlantActionTabs v-model="actionTab">
     <template #action>
      <div class="dialog-form-grid"><div class="field"><label for="plant-maintenance-type">{{ t('plants.maintenance.type') }}</label><select v-app-select="{ filter: $t('selectControl.filter'), empty: $t('selectControl.empty') }" id="plant-maintenance-type" v-bind="maintenanceForm.type === '__new__' ? {} : careValidation.attrs('type')" v-model="maintenanceForm.type" :disabled="busy"><option value="">{{ t('plants.maintenance.choose') }}</option><option v-for="type in builtInMaintenanceTypes" :key="type" :value="type">{{ maintenanceLabel(type, t) }}</option><option v-for="type in savedMaintenanceTypes" :key="type" :value="`saved:${type}`">{{ type }}</option><option value="__new__">{{ t('plants.maintenance.newType') }}</option></select><small v-if="careValidation.fields.value.type && maintenanceForm.type !== '__new__'" id="plant-maintenance-type-error" class="field-error" role="alert">{{ t(careValidation.fields.value.type) }}</small></div>
    <div v-if="maintenanceForm.type === '__new__'" class="field"><label for="plant-maintenance-custom-type">{{ t('plants.maintenance.customType') }}</label><InputText placeholder="" :status="!!careValidation.fields.value.type ? 'error' : undefined" v-bind="careValidation.attrs('type')" v-model:value="maintenanceForm.customType" maxlength="80" :disabled="busy" :input-props="{ 'id': 'plant-maintenance-custom-type', 'required': true, 'aria-invalid': !!careValidation.fields.value.type, 'aria-describedby': careValidation.fields.value.type ? 'plant-maintenance-type-help plant-maintenance-custom-type-error' : 'plant-maintenance-type-help' }"></InputText><small id="plant-maintenance-type-help">{{ t('plants.maintenance.reuseHelp') }}</small><small v-if="careValidation.fields.value.type" id="plant-maintenance-custom-type-error" class="field-error" role="alert">{{ t(careValidation.fields.value.type) }}</small></div>
    <div class="field"><label for="plant-maintenance-date">{{ t('plants.occurredAt') }}</label><input id="plant-maintenance-date" v-bind="careValidation.attrs('occurred_at')" v-model="maintenanceForm.occurredAt" type="datetime-local" :disabled="busy" /><small>{{ t('plants.nowHelp') }}</small><small v-if="careValidation.fields.value.occurred_at" id="plant-maintenance-date-error" class="field-error" role="alert">{{ t(careValidation.fields.value.occurred_at) }}</small></div></div>
     </template>
     <template #comment>
      <div class="field"><label for="plant-maintenance-comment">{{ t('plants.comment') }}</label><CommentField :validation-error="careValidation.fields.value.comment" id="plant-maintenance-comment" v-model="maintenanceForm.comment" :plant="maintenanceFor" :action="{ ...maintenanceForm, kind: 'maintained', type: chosenMaintenanceType }" :attachments="attachmentFiles" :disabled="busy" @failure="failure" /></div>
     </template>
     <template #attachments>
      <PlantActionAttachments :validation-error="careValidation.fields.value.document_ids" v-model="attachmentFiles" :key="maintenanceFor.id" :location="maintenanceFor.location" :name="maintenanceFor.name" :disabled="busy" @busy="attachmentBusy = $event" @pending="attachmentPending = $event" @failure="failure" />
     </template>
    </PlantActionTabs>
   </form>
<template #footer><div class="dialog-actions"><Button :aria-label="t('plants.cancel')" type="default" :disabled="busy" @click="closeCare"><template #icon><AppIcon name="close" /></template><span>{{ t('actions.cancel') }}</span></Button><Button :form="`${dialogId}-3`" attr-type="submit" :aria-label="t('plants.maintenance.confirm')" :disabled="busy || !chosenMaintenanceType || attachmentPending" :loading="busy" type="primary"><template #icon><AppIcon name="scissors" /></template><span>{{ t('actions.record') }}</span></Button></div></template></FormDialog>
   <DetailDialog v-if="detailOpen && !formOpen && !actionFor && !wateringFor && !maintenanceFor" record :title="selected?.name ?? t('plants.title')" :close-label="t('plants.closeDetail')" :busy="busy" :error="error ? t(error) : ''" @close="closeDetail"><template #controls><RecordPager v-if="!initialAction" :rows="siblings ?? rows" :current="detailId" :busy="busy || loading" @select="recordRoute.switchRecord" /></template><template #header><div class="record-title"><span class="record-title-symbol"><AppIcon name="leaf" /></span><div><span class="record-eyebrow">{{ t('recordDetails.plantRecord') }}</span><h3>{{ selected ? plantTitle(selected) : t('plants.title') }}</h3><span v-if="selected" class="record-reference card-reference" :title="selected.id">#{{ selected.id.slice(0, 8) }}</span></div></div></template>
    <PlantContainerDialog v-if="containerTarget && selected?.id === containerTarget.id" :plant="containerTarget"
     @close="containerTarget = null" @saved="containerSaved" @access-lost="containerTarget = null; failure($event)" />
    <DetailDialog v-if="showTrichomes && selected" module icon="microscope" :title="t('plants.trichomes') + ' · ' + plantTitle(selected)" :reference="selected.givenName === null ? selected.id : undefined" :close-label="t('actions.close')" @close="showTrichomes = false">
     <TrichomeLab :key="selected.id" :plant="{ id: selected.id, name: plantTitle(selected) }" @access-lost="failure" />
    </DetailDialog>
    <Message v-if="uploadedPhoto" closable type="info">{{ t('plants.photoUploadRetained') }}</Message>
    <p v-if="loading" role="status">{{ t('plants.loading') }}</p>
    <Message class="plant-feedback" v-if="notice" closable type="success" role="status">{{ t(notice) }}</Message>
    <section v-if="selected" class="plant-detail record-detail" :aria-label="selected.name">
     <nav class="record-actions" :aria-label="t('recordDetails.actions')">
      <div v-if="selected.canManage" class="record-action-group record-care-actions">
       <Button v-if="selected.watering?.status !== 'unavailable'" class="quick-care"
        :aria-label="t('plants.watering.record')" :title="t('plants.watering.record')" data-action-icon="water"
        :disabled="busy || loading" @click="openWatering(selected)">
        <AppIcon name="water" /><span>{{ t('recordDetails.water') }}</span>
       </Button>
       <Button v-if="canRecordMaintenance(selected.phase)" class="quick-care"
        :aria-label="t('plants.maintenance.record')" :title="t('plants.maintenance.record')" data-action-icon="scissors"
        :disabled="busy || loading" @click="openMaintenance(selected)">
        <AppIcon name="scissors" /><span>{{ t('recordDetails.maintenance') }}</span>
       </Button>
       <Button v-if="canCreateCutting" data-testid="plant-create-cutting" class="quick-care" data-action-icon="sprout"
        :aria-label="t('plants.propagation.cutting')" :title="t('plants.propagation.create')" :disabled="busy || loading" @click="edit(null, { source: selected })">
        <AppIcon name="sprout" /><span>{{ t('plants.propagation.cutting') }}</span>
       </Button>
       <Button v-for="available in availablePlantActions(selected)" :key="available.id" class="stage-command"
        :data-action-icon="plantActionIcon(available.id)" :aria-label="t('plants.actionFor', { action: actionLabel(available.id, t), name: selected.name })"
        :title="actionLabel(available.id, t)" :disabled="busy || loading" @click="openAction(selected, available.id)" type="primary">
        <AppIcon :name="plantActionIcon(available.id)" /><span class="record-action-label">{{ actionLabel(available.id, t) }}</span>
       </Button>
      </div>
      <div class="record-action-group record-management-actions">
       <div class="record-action-group record-tools">
        <Button :disabled="busy || loading" :title="t('plants.trichomes')" :aria-label="t('plants.trichomes')" @click="showTrichomes = true">
         <AppIcon name="microscope" /><span class="record-action-label">{{ t('plants.trichomes') }}</span>
        </Button>
        <RecordQrButton :record="{ type: 'plant', id: selected.id, name: plantTitle(selected) }" :disabled="busy || loading" />
       </div>
       <Button v-if="selected.canManage" :aria-label="t('plants.edit', { name: selected.name })" :title="t('recordDetails.edit')"
        :disabled="busy || loading" @click="edit(selected)" data-action-icon="edit">
        <AppIcon name="edit" /><span class="record-action-label">{{ t('recordDetails.edit') }}</span>
       </Button>
       <Button v-if="selected.canDelete" type="error" :aria-label="t('plants.delete', { name: selected.name })" :title="t('recordDetails.delete')"
        :disabled="busy || loading" @click="error = ''; deleting = true" data-action-icon="trash">
        <AppIcon name="trash" /><span class="record-action-label">{{ t('recordDetails.delete') }}</span>
       </Button>
      </div>
     </nav>
     <div class="record-badges stage-tags" :data-delay="selectedStageDelay"><span class="record-badge stage-tag"><PlantPhaseIcon :phase="selected.phase" />{{ phaseLabel(selected.phase, t) }}</span><PlantBadges :plant="selected" /><span v-if="selectedAge" class="record-badge stage-tag" data-testid="plant-age-badge" :aria-label="`${t('recordDetails.phaseAge')} : ${selectedAge}`"><AppIcon name="clock" />{{ selectedAge }}</span></div>
     <PlantExpectedActions class="plant-priorities" :plant="selected" />
     <dl v-if="selected.sourcePlant || selected.cuttingsCount || selected.isMother || selected.startedAt || selected.phaseStartedAt || selected.phaseDueAt && !['maturation', 'archived'].includes(selected.phase) || selected.container || selected.canChangeContainer || selected.harvestWeightGrams" class="record-metrics plant-summary-metrics" :aria-label="t('recordDetails.details')">
      <div v-if="plantPhases.includes('cutting') && selected.cuttingsCount" class="record-metric">
       <dt><AppIcon name="sprout" />{{ t('plants.propagation.quantity') }}</dt>
       <dd>{{ selected.cuttingsCount }}</dd>
      </div>
      <div v-if="plantPhases.includes('cutting') && selected.sourcePlant" class="record-metric">
       <dt><AppIcon name="leaf" />{{ t('plants.propagation.source') }}</dt>
       <dd><button type="button" class="plant-source" data-testid="plant-source" :disabled="busy || loading" @click="detail(selected.sourcePlant)">
        <span><PlantLabel :plant="selected.sourcePlant" /></span><AppIcon name="arrow" />
       </button></dd>
      </div>
      <div v-if="selected.startedAt" class="record-metric"><dt><AppIcon :name="plantPhases.includes('cutting') && selected.isCutting ? 'sprout' : 'seed'" />{{ t(plantPhases.includes('cutting') && selected.isCutting ? 'plants.propagation.startedAt' : 'plants.startedAt') }}</dt><dd>{{ date(selected.startedAt) }}</dd></div>
      <div v-if="selected.phaseStartedAt && (selected.phase !== 'cutting' || selected.phaseStartedAt !== selected.startedAt)" class="record-metric"><dt><PlantPhaseIcon :phase="selected.phase" />{{ t('plants.phaseStarted') }}</dt><dd>{{ date(selected.phaseStartedAt) }}</dd></div>
      <div v-if="selected.isMother || (selected.phase === 'cutting' && !selected.phaseDueAt)" class="record-metric"><dt><AppIcon name="clock" />{{ t('plants.due') }}</dt><dd>{{ t('plants.indefinite') }}</dd></div>
      <div v-else-if="selected.phaseDueAt && !['maturation', 'archived'].includes(selected.phase)" class="record-metric"><dt><AppIcon name="clock" />{{ t('plants.due') }}</dt><dd class="stage-due" :data-delay="selectedStageDelay">{{ date(selected.phaseDueAt) }}</dd></div>
      <div v-if="selected.container || selected.canChangeContainer" class="record-metric pot-metric">
       <dt><AppIcon name="pot" />{{ t('plants.containers.currentLabel') }}</dt>
       <dd>
        <span v-if="selected.container">{{ selected.container.name }} · {{ new Intl.NumberFormat(locale).format(Number(selected.container.capacityLiters)) }} L</span>
        <span v-else>{{ t('plants.containers.none') }}</span>
        <ListActionButton v-if="selected.canChangeContainer" :icon="selected.container ? 'edit' : 'plus'"
         :label="t(selected.container ? 'plants.containers.change' : 'plants.containers.assign')" :disabled="busy || loading" @click="containerTarget = selected" />
       </dd>
      </div>
      <div v-if="selected.harvestWeightGrams" class="record-metric"><dt><AppIcon name="harvest" />{{ t('recordDetails.harvestWeight') }}</dt><dd>{{ new Intl.NumberFormat(locale, { style: 'unit', unit: 'gram', maximumFractionDigits: 2 }).format(Number(selected.harvestWeightGrams)) }}</dd></div>
     </dl>
     <div class="record-overview"><PhotoGallery :key="`${selected.id}:${selected.version}`" kind="plant" :record-id="selected.id" :name="selected.name" :cover-url="selected.photoUrl" @failure="failure"><template #actions><RecordPhotoActions overlay v-if="selected.canManage" :disabled="busy || loading" :has-photo="selected.hasOwnPhoto" :fetch-photos="photosApi.library" @select="setPhoto" :upload-file="uploadPhoto" :upload-error="error ? t(error) : ''" @access-lost="failure" /></template></PhotoGallery>
      <div class="record-summary"><LocationTrail class="record-location" :location="selected.location" />
       <PlantWateringSummary v-if="selected.watering" :watering="selected.watering" />
       <RichNotes v-if="selected.notes" class="plant-notes record-note" :value="selected.notes" />
      </div>
     </div>
     <details v-if="hardware.length" :open="!!selected.measurements?.length" v-remember-disclosure="`${selected.id}:hardware`" class="plant-hardware-details plant-detail-disclosure">
      <DisclosureSummary icon="device">
       <span>{{ t('plants.hardwareChannels') }}</span>
       <small>{{ t('plants.hardwareReadings', selected.measurements?.length ?? 0) }}</small>
      </DisclosureSummary>
      <ul class="plant-hardware-list plant-disclosure-content">
       <li v-for="{ id, device, readings } in hardware" :key="id" class="plant-hardware-row" :aria-label="device?.name ?? readings[0]?.device.name">
        <PlantHardwareIdentity v-if="device" :device="device" />
        <strong v-else>{{ readings[0]?.device.name }}</strong>
        <PlantReadings v-if="readings.length" inline compact show-empty :limit="0" :context-key="`record:${selected.id}:${id}`" :readings="readings" @access-lost="failure" />
        <div v-if="device?.canActivate && selected.canManage && selected.watering.status !== 'unavailable'" class="plant-hardware-control">
         <PumpControl :disabled="busy || loading" :asset-id="id" :name="device.name" :plant-id="selected.id" @saved="detail(selected)" @access-lost="failure" />
        </div>
       </li>
      </ul>
     </details>
     <details v-remember-disclosure="`${selected.id}:strain`" class="plant-strain-details plant-detail-disclosure">
      <DisclosureSummary icon="strain">{{ t('plants.strainAndDurations') }}</DisclosureSummary>
      <div class="plant-strain-content plant-disclosure-content">
       <PlantStrainSummary :key="selected.id" :strain="selected.strain" @access-lost="failure" />
       <section class="record-section">
        <div class="record-section-heading">
         <h4><AppIcon name="clock" />{{ t('catalog.durationsTitle') }}</h4>
         <ListActionButton v-if="selected.canManage" icon="edit" :label="t('plants.durationEdit')" :disabled="busy || loading" @click="edit(selected, { tab: 'durations' })" />
        </div>
        <RecordDurations :entries="selectedDurations" :current="selected.phase" :originals="selected.durationSnapshot.original_durations" />
       </section>
      </div>
     </details>
     <PlantReview :key="selected.id + ':' + selected.version" :plant="selected" @open="detail($event)" />
     <details ref="historySection" open v-remember-disclosure="`${selected.id}:history`" class="plant-history-details plant-detail-disclosure">
      <DisclosureSummary icon="journal"><span>{{ t('plants.history') }}</span><small>{{ t('recordDetails.newestFirst') }}</small></DisclosureSummary>
      <div class="plant-disclosure-content"><PlantTimeline :key="selected.id" :plant="selected" :events="events" :busy="busy || loading" @corrected="correctionSaved" @download="downloadAttachment" @access-lost="failure" />
       <CollectionPagination v-if="historyLast > 1" :page="historyPage" :last-page="historyLast" :total="historyTotal" :disabled="busy || loading" :label="t('plants.historyPagination')" :previous-label="t('plants.previous')" :next-label="t('plants.next')" @page="historyQuery.go($event)" />
      </div>
     </details>
    </section></DetailDialog>
   <p v-if="!detailOnly && loading && !detailOpen" role="status">{{ t('plants.loading') }}</p><p v-else-if="!detailOnly && !rows.length && !error && !loading">{{ t('plants.empty') }}</p>
   <PlantChannelDialog v-if="channelTarget" :plant-id="channelTarget.id" :name="channelTarget.name" @close="channelTarget = null"
    @saved="channelTarget = null; load(page, true); emit('changed')" @access-lost="channelTarget = null; failure($event)" />
   <PlantBatchActions :selection-target="selectionHeader" v-if="!detailOnly" v-model="batchSelection" :plants="rows" :disabled="busy || loading" @changed="load(page, true); emit('changed')" @access-lost="failure" />
   <CollectionLayout preference-key="plants" grid-class="plant-grid photo-card-grid" v-if="!detailOnly" :inert="detailOpen" :aria-hidden="detailOpen ? true : undefined"><template #default><li v-for="row in rows" :key="row.id" :data-testid="`plant-row-${row.id}`"><PlantPhotoCard @configure-channels="channelTarget = row" @changed="load(page); emit('changed')" @access-lost="failure" :plant="row" selectable :selected="batchIds.has(row.id)" @select="toggleBatch(row.id, $event)" registry :loading="busy || loading" @open="detail(row)" @water="openWatering(row)" @maintenance="openMaintenance(row)" @edit="edit(row)" @lifecycle="openAction(row)" /></li></template>
<template #table><PlantTable :rows="rows" @configure-channels="channelTarget = $event" selectable :selected-ids="batchSelection" :loading="busy || loading" @select="toggleBatch" @open="detail" @water="openWatering" @maintenance="openMaintenance" @edit="edit" @lifecycle="openAction" @changed="load(page); emit('changed')" @access-lost="failure" /></template></CollectionLayout>
   <CollectionPagination v-model:page-size="pageSize" v-if="!detailOnly" :page="page" :last-page="lastPage" :total="total" :disabled="busy || loading" :label="t('plants.pagination')" :previous-label="t('plants.previous')" :next-label="t('plants.next')" @page="collectionQuery.go($event)" /></template></Card></template>

<style scoped>
.plant-location-scope { display: flex; align-items: center; gap: var(--space-2); font-size: .8rem; color: var(--theme-muted); overflow-wrap: anywhere; }.plant-location-scope svg { width: 1rem; height: 1rem; flex-shrink: 0; }

.detail-only { padding: 0; background: transparent; box-shadow: none; }
.detail-only :deep(.n-card__content) { padding: 0; gap: 0; }
.pot-metric dd { display: flex; align-items: center; justify-content: space-between; gap: var(--ui-control-gap); min-width: 0; }
.pot-metric dd > span { min-width: 0; }
.pot-metric dd > button { flex-shrink: 0; }
.plant-detail .plant-priorities { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2); }
.plant-priorities :deep(.expected-action) { flex: 1 1 17rem; }
.plant-priorities :deep(.expected-actions-heading) { margin: 0 var(--space-1) 0 0; }
.plant-detail :deep(.gallery-stage:not(.has-photo)) { aspect-ratio: auto; height: 11rem; }
@media (max-width: 380px) {
 .plant-detail .record-management-actions .record-tools { gap: var(--space-1); }
}
@media (max-width: 700px) {
 .plant-detail .record-care-actions:has(.quick-care + button) { width: 100%; }
 .plant-detail .record-care-actions:has(.quick-care + button) .quick-care { width: 2.75rem; min-width: 2.75rem; padding: 0; }
 .plant-detail .record-care-actions:has(.quick-care + button) .quick-care :deep(.n-button__content > span) { display: none; }
 .plant-detail .stage-command:not(:only-child) { flex: 1 1 6rem; min-width: 0; padding-block: var(--space-1); }
 .plant-detail .stage-command :deep(.n-button__content) { min-width: 0; overflow-wrap: anywhere; }
 .plant-detail .plant-summary-metrics { grid-template-columns: 1fr; gap: var(--space-1); }
 .plant-summary-metrics .record-metric {
  display: grid; grid-template-columns: minmax(0, 1fr) fit-content(50%); align-items: center;
  gap: var(--space-2); padding: var(--space-2) var(--space-3);
 }
 .plant-summary-metrics dt { margin: 0; }
 .plant-summary-metrics dd { text-align: end; font-size: .75rem; }
 .plant-detail :deep(.gallery-stage:not(.has-photo)) { height: 6rem; }
 .plant-detail :deep(.gallery-empty) { gap: var(--space-1); font-size: .7rem; }
 .plant-detail :deep(.photo-placeholder-mark) { width: 2rem; height: 2.5rem; }
}
@media (max-width: 360px) {
 .plant-detail .record-care-actions:has(.quick-care:nth-child(3)) .stage-command {
  flex: 0 0 2.75rem; padding: 0;
 }
 .plant-detail .record-care-actions:has(.quick-care:nth-child(3)) .record-action-label { display: none; }
}
.plant-detail { min-width: 0; }

.plant-card { padding: var(--space-3); } h2, h3 { margin: 0; letter-spacing: -.025em; } p { font-size: .9rem; line-height: 1.6; }
.plant-heading, .plant-toolbar { display: flex; flex-wrap: wrap; gap: var(--space-3); }
.plant-heading { justify-content: space-between; align-items: center; }
.plant-toolbar { align-items: end; justify-content: flex-start; margin: var(--ui-content-gap) 0; } .plant-toolbar .field { margin: 0; }
.plant-panel { border: 1px solid var(--theme-border, #c1d3c8); border-radius: 1rem; padding: var(--space-6); margin: var(--ui-content-gap) 0; background: var(--theme-subtle, #f5faf7); }
fieldset { border: 1px solid var(--theme-border, #c1d3c8); border-radius: .75rem; padding: var(--space-4); margin: var(--ui-content-gap) 0; min-width: 0; } legend { font-weight: 600; font-size: .9rem; }
input, select, textarea { font: inherit; border: 1px solid var(--theme-border, #aebfb5); border-radius: .5rem; padding: var(--space-3); background: var(--theme-surface, white); color: inherit; max-width: 100%; } textarea { width: 100%; }
input:focus-visible, select:focus-visible, textarea:focus-visible{ outline: 2px solid var(--theme-focus, #08764b); outline-offset: 3px; }
p, h3, li { overflow-wrap: anywhere; } .plant-notes { white-space: pre-wrap; }
details { margin: var(--ui-content-gap) 0; } dl { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--space-3); } dt { font-size: .8rem; font-weight: 600; } dd { margin: var(--space-1) 0 0; }
@media (max-width: 700px) { dl { grid-template-columns: 1fr; } .plant-card { padding: 0; } .plant-panel { padding: var(--space-4); } }
.plant-duration-inputs, .plant-strain-content { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 17rem), 1fr)); gap: var(--ui-content-gap); }
.plant-duration-inputs .field { min-width: 0; margin: 0; }
.duration-help { margin: 0; font-size: .8rem; color: var(--theme-muted); }
.duration-reset { display: inline-flex; align-items: center; gap: var(--space-1); padding: var(--space-1) 0; border: 0; background: none; font-size: .72rem; color: var(--theme-focus); cursor: pointer; }
.duration-reset svg { width: .9rem; height: .9rem; }
.plant-strain-content .record-section { min-width: 0; margin: 0; }
.plant-history-details { scroll-margin-block-start: var(--ui-content-gap); }
.plant-history-details .collection-pagination { margin-top: var(--ui-content-gap); }
.plant-editor-tabs { min-width: 0; width: 100%; }
.plant-source { display: inline-flex; gap: var(--ui-icon-gap); align-items: center; max-width: 100%; padding: 0; border: 0; background: none; color: var(--theme-accent); font: inherit; text-align: start; cursor: pointer; }
.plant-source:hover span { text-decoration: underline; }
.plant-source svg { width: .9rem; height: .9rem; flex-shrink: 0; }
.plant-editor-panel { display: grid; gap: var(--ui-content-gap); min-width: 0; }
.plant-editor-panel > .field { margin-block: 0; }
</style>
