import { computed, nextTick, ref, watch, type Ref } from 'vue';
import type { PlantAction } from '../api/plants';
import { queryString, useRecordQuery } from './route-query';

type QuickAction = 'maintenance' | 'edit';
type Target = { id: string; name: string };
const focusTargets = { edit: '.plant-edit', maintenance: '.plant-maintenance', detail: '.open-plant' };

export function useDashboardPlantDialogs(loading: Ref<boolean>, reload: () => Promise<void>) {
  const route = useRecordQuery('plant');
  const selectedPlantId = ref<string | null>(queryString(route.route.query.plant) || null);
  const selectedPlantAction = ref<QuickAction | null>(null);
  const waterTarget = ref<Target | null>(null);
  const lifecycleTarget = ref<(Target & { action: PlantAction }) | null>(null);
  const dialogOpen = computed(() => !!(selectedPlantId.value || waterTarget.value || lifecycleTarget.value));
  let pendingFocus: { id: string; selector: string } | null = null;

  function openPlant(id: string, action: QuickAction | null = null) {
    selectedPlantAction.value = action;
    selectedPlantId.value = id;
    if (!action) void route.open(id);
  }

  function restorePlantFocus() {
    if (!pendingFocus || loading.value) return;
    const { id, selector } = pendingFocus;
    const target = document.querySelector<HTMLButtonElement>(`[data-testid="plant-card-${CSS.escape(id)}"] ${selector}`);
    if (!target) {
      document.querySelector<HTMLButtonElement>('.refresh-button')?.focus();
      pendingFocus = null;
    } else if (!target.disabled && !target.closest('[inert]')) {
      target.focus();
      if (document.activeElement === target) pendingFocus = null;
    }
  }

  function closePlant(syncRoute = true) {
    const id = selectedPlantId.value;
    if (id) pendingFocus = { id, selector: focusTargets[selectedPlantAction.value ?? 'detail'] };
    selectedPlantId.value = null;
    selectedPlantAction.value = null;
    if (syncRoute) void route.close();
    void nextTick(restorePlantFocus);
  }

  function actionSaved() {
    waterTarget.value = null;
    lifecycleTarget.value = null;
    void reload();
  }

  watch(
    () => route.route.query.plant,
    (value) => {
      const id = queryString(value);
      if (id) {
        selectedPlantAction.value = null;
        selectedPlantId.value = id;
      } else if (selectedPlantId.value && !selectedPlantAction.value) closePlant(false);
    },
  );

  return {
    selectedPlantId,
    selectedPlantAction,
    openPlant,
    closePlant,
    restorePlantFocus,
    waterTarget,
    lifecycleTarget,
    actionSaved,
    dialogOpen,
  };
}
