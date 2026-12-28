<script setup lang="ts">
import { instanceDate } from '../lib/date-time.ts';
import { computed, nextTick, onUnmounted, ref, useId, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton as Button, NAlert as Message } from 'naive-ui';
import PlantContainerFields from './PlantContainerFields.vue';
import AppIcon from './AppIcon.vue';
import ListActionButton from './ListActionButton.vue';
import FertilizerTimeline from './FertilizerTimeline.vue';
import DisclosureSummary from './DisclosureSummary.vue';
import DiscardChangesDialog from './DiscardChangesDialog.vue';
import { useRememberDisclosure } from '../lib/disclosure-preferences';
import { useUnsavedChanges } from '../lib/unsaved-changes';
import type { FertilizerPlan } from '../lib/fertilizer-periods';
import { plantsApi, type Plant } from '../api/plants';
import { inventoryLocationLabel } from '../lib/inventory-location';
import { containerError, emptyInventoryDraft, fertilizerAmount, validDose, type PlantInventoryDraft } from '../lib/plant-inventory';
const vRememberDisclosure = useRememberDisclosure('PlantInventoryFields');
const props = withDefaults(defineProps<{ plant: Pick<Plant, 'id'>; enabled: boolean; disabled?: boolean; action?: string; withFertilizer?: boolean; at?: string | null }>(), { withFertilizer: true });
const model = defineModel<PlantInventoryDraft>({ required: true });
const emit = defineEmits<{ failure: [cause: unknown]; dirty: [value: boolean] }>();
const { t } = useI18n();
const key = (name: string) => `plants.${props.action ? 'substrates' : 'fertilizers'}.${name}`; const id = useId();
const schedule = ref<FertilizerPlan | null>(null);
const outdated = ref(false);
const loading = ref(false); const loaded = ref(false); const loadError = ref(false); const canConsume = ref(false); const error = ref('');
let baseline = '';
const suggestionsDirty = computed(() => loaded.value && JSON.stringify(model.value) !== baseline);
const suggestionGuard = useUnsavedChanges(suggestionsDirty, loading, { guardRoute: false });
async function refresh() { if (await suggestionGuard.confirmDiscard()) await load(); }
let active = true; let sequence = 0;
onUnmounted(() => { active = false; sequence++; });
async function load() {
 const current = ++sequence; loading.value = true; loadError.value = false;
 try {
  const at = props.at ? instanceDate(props.at) : null;
  const result = await plantsApi.consumables(props.plant.id, props.action, at && Number.isFinite(+at) ? at.toISOString() : undefined);
  if (!active || current !== sequence) return;
  canConsume.value = result.canConsume; schedule.value = result.schedule ?? null; outdated.value = false;
  if (!model.value.waterLiters) model.value.waterLiters = result.waterLiters ?? '';
  model.value.rows = result.products.map(product => ({ product, quantity: product.quantity, balanceId: product.balances.length === 1 ? product.balances[0].id : '' }));
  model.value.removeContainer = false;
  model.value.currentContainer = result.currentContainer;
  model.value.container = result.container ? { product: result.container, balanceId: result.container.balances.length === 1 ? result.container.balances[0].id : '', previous: '' } : undefined;
  baseline = JSON.stringify(model.value);
  loaded.value = true; emit('dirty', false);
 } catch (cause) { if (active && current === sequence) { loadError.value = true; emit('failure', cause); } }
 finally { if (active && current === sequence) loading.value = false; }
}
watch(() => props.at, () => {
 if (props.action || !props.enabled) return;
 if (suggestionsDirty.value) { outdated.value = true; return; }
 void load();
});
watch([() => props.plant.id, () => props.action], () => { sequence++; model.value = emptyInventoryDraft(); schedule.value = null; outdated.value = false; baseline = ''; loaded.value = false; loading.value = false; });
watch([() => props.plant.id, () => props.action, () => props.enabled], () => { if (props.enabled && !loaded.value && !loading.value) void load(); }, { immediate: true });
watch(model, () => { error.value = ''; if (loaded.value) emit('dirty', JSON.stringify(model.value) !== baseline); }, { deep: true });
function amount(quantity: string) { return props.action ? (validDose(quantity) ? Number(quantity).toFixed(3) : null) : fertilizerAmount(quantity, model.value.waterLiters); }
function validate() {
 if (!props.enabled) return true;
 error.value = loading.value || loadError.value || !loaded.value ? 'plants.stock.loadRequired' : '';
 if (model.value.waterLiters && !validDose(model.value.waterLiters)) error.value = 'plants.fertilizers.invalidVolume';
 for (const row of props.withFertilizer === false ? [] : model.value.rows) {
  const balance = row.product.balances.find(value => value.id === row.balanceId);
  const used = amount(row.quantity);
  if (!canConsume.value) error.value = 'plants.stock.permission';
  else if (!row.product.available) error.value = 'plants.stock.invalidProduct';
  else if (!balance) error.value = 'plants.stock.invalidSource';
  else if (!used || row.product.unit === 'piece' && Number(used) % 1 !== 0) error.value = 'plants.stock.invalidQuantity';
  else if (Number(used) > Number(balance.quantity)) error.value = 'plants.stock.insufficientStock';
  if (error.value) break;
 }
 if (!error.value) error.value = containerError(model.value, canConsume.value);
 if (error.value) { void nextTick(() => document.getElementById(`${id}-section`)?.focus()); return false; }
 return true;
}
defineExpose({ validate, loading });
</script>
<template>
 <DiscardChangesDialog v-if="suggestionGuard.pending.value" @decision="suggestionGuard.finish" />
 <section v-show="enabled" :id="`${id}-section`" class="stock-fields dialog-wide" tabindex="-1" :data-testid="action ? 'action-substrates' : 'watering-fertilizers'">
  <p v-if="loading" role="status">{{ t('plants.loading') }}</p>
  <Message v-if="loadError" type="error" closable>{{ t('plants.stock.loadRequired') }}</Message>
  <Button v-if="loadError" attr-type="button" type="default" :disabled="disabled || loading" @click="refresh">
   <template #icon><AppIcon name="refresh" /></template>{{ t('actions.refresh') }}
  </Button>

  <template v-if="loaded">
   <Message v-if="withFertilizer !== false && !canConsume && model.rows.length" type="warning" closable>{{ t('plants.stock.permission') }}</Message>
   <Message v-if="outdated" type="info" closable>{{ t('plants.fertilizerSchedule.dateChanged') }}
    <Button attr-type="button" :disabled="disabled || loading" type="primary" @click="refresh">
     <template #icon><AppIcon name="refresh" /></template>{{ t('plants.fertilizerSchedule.refresh') }}
    </Button>
   </Message>
   <details v-if="schedule?.periods.length" v-remember-disclosure="'watering-fertilizer-schedule'">
    <DisclosureSummary :level="3" icon="leaf">{{ t('plants.fertilizerSchedule.title') }}</DisclosureSummary>
    <FertilizerTimeline :periods="schedule.periods" :duration-days="schedule.durationDays" />
    <p class="record-note">{{ t('plants.fertilizerSchedule.help') }}</p>
   </details>
   <div v-if="!action" class="field">
    <label :for="`${id}-volume`">{{ t('plants.fertilizers.volume') }}</label>
    <input :id="`${id}-volume`" v-model="model.waterLiters" type="text" inputmode="decimal" :disabled="disabled" placeholder="1" />
   </div>

   <section v-if="withFertilizer !== false" class="stock-section">
    <div class="stock-heading">
     <h4><AppIcon :name="action ? 'box' : 'leaf'" />{{ t(key('title')) }}</h4>
     <p class="record-note">{{ t(key(model.rows.length ? 'help' : 'empty')) }}</p>
    </div>
    <div v-for="(row, index) in model.rows" :key="row.product.id" class="stock-item fertilizer-row">
     <header>
      <strong>{{ row.product.name || t('plants.fertilizers.unavailable') }}</strong>
      <ListActionButton type="button" icon="trash" severity="danger" :label="t(key('remove'))" :disabled="disabled" @click="model.rows.splice(index, 1)" />
     </header>
     <p v-if="!row.product.available" class="field-error">{{ t('plants.stock.invalidProduct') }}</p>
     <div class="stock-inputs">
      <div class="field">
       <label :for="`${id}-dose-${index}`">{{ t(key('dose'), { unit: row.product.unit }) }}</label>
       <input :id="`${id}-dose-${index}`" v-model="row.quantity" type="text" inputmode="decimal" :disabled="disabled || !canConsume" />
      </div>
      <div class="field">
       <label :for="`${id}-source-${index}`">{{ t('plants.fertilizers.source') }}</label>
       <select :id="`${id}-source-${index}`" v-model="row.balanceId" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }" :disabled="disabled || !canConsume">
        <option value="" disabled>{{ t('plants.fertilizers.chooseSource') }}</option>
        <option v-for="balance in row.product.balances" :key="balance.id" :value="balance.id">{{ inventoryLocationLabel(balance.location) }} · {{ Number(balance.quantity) }} {{ row.product.unit }}</option>
       </select>
      </div>
     </div>
     <small v-if="!action" class="fertilizer-total">{{ t('plants.fertilizers.used', { quantity: amount(row.quantity) ?? '—', unit: row.product.unit }) }}</small>
    </div>
   </section>

   <PlantContainerFields v-if="action && (action.startsWith('repot') || model.container || model.currentContainer)"
    :key="plant.id + action" v-model="model" v-model:loading="loading" :disabled="disabled || !canConsume" @failure="emit('failure', $event)" />
  </template>
  <Message v-if="error" type="error" closable role="alert">{{ t(error) }}</Message>
 </section>
</template>

<style scoped src="../styles/plant-stock.css"></style>
