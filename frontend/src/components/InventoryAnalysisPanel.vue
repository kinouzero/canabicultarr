<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref } from 'vue';
import { RouterLink } from 'vue-router';
import { useI18n } from 'vue-i18n';
import AppIcon from './AppIcon.vue';
import AppMessage from './AppMessage.vue';
import { ApiError } from '../api/auth';
import { inventoryApi, type StockAnalysis, type StockUnit } from '../api/inventory';
import { formatDateTime } from '../lib/date-time';
import { queryField, useCollectionQuery } from '../lib/collection-query';
import { inventoryTabs } from '../tab-paths';

const emit = defineEmits<{ accessLost: [cause: ApiError] }>();
const { t, locale } = useI18n();
const periods = [7, 30, 90];
const days = ref(30);
const result = ref<StockAnalysis | null>(null);
const loading = ref(false);
const error = ref(false);
let request = 0;

const groups = computed(() => {
 const units = new Map<StockUnit, StockAnalysis['consumption']>();
 for (const entry of result.value?.consumption ?? []) {
  if (!units.has(entry.unit)) units.set(entry.unit, []);
  units.get(entry.unit)!.push(entry);
 }
 return units;
});

function quantity(value: string, maximumFractionDigits = 3) {
 return Number(value).toLocaleString(locale.value, { maximumFractionDigits });
}

async function load() {
 const current = ++request;
 loading.value = true;
 error.value = false;
 result.value = null;
 try {
  const data = await inventoryApi.analysis(days.value);
  if (current === request) result.value = data;
 } catch (cause) {
  if (current !== request) return;
  error.value = true;
  if (cause instanceof ApiError && [401, 403].includes(cause.status)) emit('accessLost', cause);
 } finally {
  if (current === request) loading.value = false;
 }
}

useCollectionQuery({ paths: [inventoryTabs.analysis], page: false, fields: { days: queryField.integer(days, periods) }, load });
defineExpose({ loading, reload: load });
onMounted(load);
onScopeDispose(() => { request++; });
</script>

<template>
 <section class="operations-panel" data-testid="inventory-analysis">
  <AppMessage v-if="error" type="error" closable role="alert">{{ t('auth.errors.requestFailed') }}</AppMessage>
  <div class="search-filters">
   <div class="filter-field">
    <label for="inventory-analysis-period">{{ t('operations.period') }}</label>
    <select id="inventory-analysis-period" v-model="days" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }"><option v-for="period in periods" :key="period" :value="period">{{ t('operations.stock.lastDays', period) }}</option></select>
   </div>
  </div>
  <p v-if="loading" role="status">{{ t('insights.loading') }}</p>
  <template v-else-if="result">
   <section class="operations-section">
    <h3><AppIcon name="chart" />{{ t('operations.stock.consumption') }}</h3>
    <div v-if="!groups.size" class="resource-empty"><AppIcon name="inventory" /><p>{{ t('operations.stock.noConsumption') }}</p></div>
    <div v-else class="insight-grid">
     <section v-for="[unit, rows] in groups" :key="unit" class="insight-panel">
      <h4>{{ t(`inventory.units.${unit}`) }}</h4>
      <ul class="operations-list">
       <li v-for="row in rows" :key="row.id">
        <RouterLink class="insight-link" :to="{ path: inventoryTabs.items, query: { stock: row.id } }">{{ row.name }}</RouterLink>
        <small v-if="row.remainingDays != null && row.dailyAverage != null" class="forecast">
         {{ t('operations.stock.dailyAverage', { quantity: quantity(row.dailyAverage, 6) }) }} ·
         {{ t('operations.stock.remainingDays', row.remainingDays) }}
        </small>
        <strong class="operation-quantity">{{ quantity(row.quantity) }}</strong>
       </li>
      </ul>
     </section>
    </div>
   </section>
   <section class="operations-section">
    <h3><AppIcon name="warning" />{{ t('operations.stock.low') }}<span v-if="result.lowStockTotal !== null">· {{ result.lowStockTotal }}</span></h3>
    <p v-if="result.restricted">{{ t('operations.stock.restricted') }}</p>
    <div v-else-if="!result.lowStock.length" class="resource-empty"><AppIcon name="inventory" /><p>{{ t('operations.stock.noLow') }}</p></div>
    <div v-else class="insight-panel">
     <ul class="operations-list">
      <li v-for="row in result.lowStock" :key="row.id">
       <RouterLink class="insight-link" :to="{ path: inventoryTabs.items, query: { stock: row.id } }">{{ row.name }}</RouterLink>
       <span class="operation-quantity">{{ t('operations.stock.balance', { quantity: quantity(row.quantity), threshold: quantity(row.threshold), unit: t(`inventory.units.${row.unit}`) }) }}</span>
      </li>
     </ul>
     <RouterLink class="insight-link" :to="{ path: inventoryTabs.items, query: { low: 'true' } }">{{ t('operations.stock.viewLow') }}</RouterLink>
    </div>
   </section>
   <p class="insight-stamp">{{ formatDateTime(result.asOf, locale) }}</p>
  </template>
 </section>
</template>

<style scoped>
.forecast { color: var(--theme-muted); }
.operation-quantity { margin-inline-start: auto; font-variant-numeric: tabular-nums; }
</style>
