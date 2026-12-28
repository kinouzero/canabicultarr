<script setup lang="ts">
import { computed, onUnmounted, useId } from 'vue';
import { useI18n } from 'vue-i18n';
import { inventoryApi, type StockBalance } from '../api/inventory';
import { inventoryLocationLabel } from '../lib/inventory-location';
import type { PlantInventoryDraft } from '../lib/plant-inventory';
import AppIcon from './AppIcon.vue';
import AppSwitch from './AppSwitch.vue';
import ListActionButton from './ListActionButton.vue';
import ReferenceSelect from './ReferenceSelect.vue';

const props = defineProps<{ disabled?: boolean; standalone?: boolean }>();
const model = defineModel<PlantInventoryDraft>({ required: true });
const loading = defineModel<boolean>('loading', { required: true });
const emit = defineEmits<{ failure: [cause: unknown] }>();
const { t, locale } = useI18n();
const capacity = (liters: string) => new Intl.NumberFormat(locale.value).format(Number(liters));
const selected = computed(() => {
 const item = model.value.container?.product;
 if (!item) return null;
 return { id: item.id, name: item.name ?? t('plants.fertilizers.unavailable'), detail: item.capacityLiters ? `${capacity(item.capacityLiters)} L` : '', disabled: !item.available };
});
const id = useId();
let active = true;
onUnmounted(() => { active = false; });

async function fetchPots(search: string, page: number) {
 const result = await inventoryApi.list({ type: 'container', state: 'active', search, per_page: '100' }, page);
 return { ...result, data: result.data.map(item => ({ id: item.id, name: item.name, detail: item.capacityLiters ? `${capacity(item.capacityLiters)} L` : t('plants.containers.noCapacity'), disabled: item.unit !== 'piece' || !item.capacityLiters })) };
}
async function choosePot(itemId: string) {
 if (props.disabled || loading.value) return;
 if (!itemId) { model.value.container = undefined; return; }
 loading.value = true;
 try {
  const item = await inventoryApi.show(itemId);
  const balances: StockBalance[] = [];
  let page = 1, last = 1;
  while (active && page <= last) {
   const result = await inventoryApi.balances(itemId, page++);
   balances.push(...result.data.filter(row => Number(row.quantity) >= 1));
   last = result.meta.last_page;
  }
  if (!active) return;
  model.value.container = {
   product: {
    id: item.id, name: item.name, unit: item.unit, capacityLiters: item.capacityLiters, quantity: '1', balances,
    available: !item.isArchived && item.type === 'container' && item.unit === 'piece' && !!item.capacityLiters,
   },
   balanceId: balances.length === 1 ? balances[0].id : '',
   previous: model.value.container?.previous ?? '',
  };
 } catch (cause) { if (active) emit('failure', cause); }
 finally { if (active) loading.value = false; }
}
</script>
<template>
 <section class="stock-section">
  <div v-if="!standalone || model.currentContainer" class="stock-heading">
   <h4 v-if="!standalone"><AppIcon name="pot" />{{ t('plants.containers.title') }}</h4>
   <p v-if="model.currentContainer" class="record-note">{{ t('plants.containers.current', { name: model.currentContainer.name, capacity: capacity(model.currentContainer.capacityLiters) }) }}</p>
  </div>
  <AppSwitch v-if="model.currentContainer" :id="`${id}-return-pot`" :model-value="!!model.removeContainer" @update:model-value="model.removeContainer = $event" :disabled="disabled || loading">{{ t('plants.containers.returnOnly') }}</AppSwitch>
  <div v-if="!model.removeContainer" class="pot-picker">
   <ReferenceSelect :label="t(model.currentContainer ? 'plants.containers.choose' : 'plants.containers.select')"
    :model-value="selected?.id ?? ''" :selected="selected" :fetch-page="fetchPots" :disabled="disabled || loading"
    @select="choosePot" @access-lost="emit('failure', $event)" />
   <ListActionButton v-if="!standalone && model.container" icon="trash" :label="t('plants.containers.remove')" :disabled="disabled || loading" @click="model.container = undefined" />
  </div>
  <div v-if="model.container && !model.removeContainer" class="stock-item" data-testid="repot-container">
   <p v-if="!model.container.product.available" role="alert" class="field-error">{{ t('plants.containers.invalid') }}</p>
   <p v-else-if="!model.container.product.balances.length" role="alert" class="field-error">{{ t('plants.stock.insufficientStock') }}</p>
   <div v-else class="stock-inputs" :class="{ 'with-previous': model.currentContainer }">
    <div class="field">
     <label :for="`${id}-pot-source`">{{ t('plants.fertilizers.source') }}</label>
     <select :id="`${id}-pot-source`" v-model="model.container.balanceId" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }" :disabled="disabled || loading">
      <option disabled value="">{{ t('plants.fertilizers.chooseSource') }}</option>
      <option v-for="balance in model.container.product.balances" :key="balance.id" :value="balance.id">{{ inventoryLocationLabel(balance.location) }} · {{ Number(balance.quantity) }}</option>
     </select>
    </div>
    <div v-if="model.currentContainer" class="field">
     <label :for="`${id}-pot-previous`">{{ t('plants.containers.previous') }}</label>
     <select :id="`${id}-pot-previous`" v-model="model.container.previous" v-app-select="{ filter: false }" :disabled="disabled || loading">
      <option disabled value="">{{ t('selectControl.choose') }}</option>
      <option value="recover">{{ t('plants.containers.recover') }}</option>
      <option value="discard">{{ t('plants.containers.discard') }}</option>
     </select>
    </div>
   </div>
   <small v-if="model.container.product.available && model.container.product.balances.length">
    {{ t('plants.containers.deduction') }}
    <template v-if="model.container.previous === 'recover'">{{ t('plants.containers.returnHelp') }}</template>
   </small>
  </div>
 </section>
</template>
<style scoped>
.pot-picker { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: var(--ui-control-gap); align-items: end; }
.pot-picker > :only-child { grid-column: 1 / -1; }
</style>
<style scoped src="../styles/plant-stock.css"></style>
