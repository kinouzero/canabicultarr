<script setup lang="ts">
import ChannelSwitchTag from '../../components/ChannelSwitchTag.vue';
import type { PlantMeasurement } from '../../api/plants';
import MeasurementQuality from '../../components/MeasurementQuality.vue';
import { useSensorHistoryRoute } from '../../lib/sensor-history-route';
import { useCollectionPageSize } from '../../lib/collection-page-size';
import CollectionPagination from '../../components/CollectionPagination.vue';
import ResetFilters from '../../components/ResetFilters.vue';
import FilterPanel from '../../components/FilterPanel.vue';
import { useCollectionSort, sortOptions } from '../../lib/collection-sorting';
import SortSelect from '../../components/SortSelect.vue';
import { assetCategoryIcon } from '../../lib/asset-category';
import { measurementNatureIcon } from '../../lib/measurement-nature-icon';
import { computed, defineAsyncComponent, onMounted, onUnmounted, ref, toRef, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { NCard as Card, NInput as InputText, NTag } from 'naive-ui';
import Message from '../../components/AppMessage.vue';
import PageTitle from '../../components/PageTitle.vue';
import DeviceAssignment from '../../components/DeviceAssignment.vue';
import AppIcon from '../../components/AppIcon.vue';
import ListActionButton from '../../components/ListActionButton.vue';
import ReferenceSelect from '../../components/ReferenceSelect.vue';
import InsightChart from '../../components/InsightChart.vue';
import InsightOptions from '../../components/InsightOptions.vue';
import { ApiError } from '../../api/auth';
import { insightsApi, type MeasurementOverview, type ReadingStatus } from '../../api/insights';
import { locationsApi } from '../../api/locations';
import { measurementTypesApi } from '../../api/sensors';
import { formatDateTime } from '../../lib/date-time';
import { queryField, useCollectionQuery } from '../../lib/collection-query';
import { useInsightPreferences } from '../../lib/insight-preferences';
const pageSize = useCollectionPageSize('measurements');
const sort = useCollectionSort('measurements', sortOptions.measurements);
const SensorHistory = defineAsyncComponent(() => import('../../components/SensorHistory.vue'));
defineProps<{ embedded?: boolean }>();
const emit = defineEmits<{ close: []; accessLost: [cause: ApiError] }>();
const { t, locale } = useI18n();
const prefs = useInsightPreferences('measurements', { site: '', type: '', status: '', pinnedOnly: false, pins: [] as string[], sections: ['summary', 'channels'] });
const activeFilters = computed(() => [prefs.site, prefs.type, prefs.status, prefs.pinnedOnly].filter(Boolean).length);
const statusIcons = { total: 'sensor', fresh: 'check', stale: 'clock', missing: 'warning', unknown: 'help', disabled: 'eyeOff' };
const metrics = ['total', 'fresh', 'stale', 'missing', 'unknown', 'disabled'] as const;
const statuses = metrics.filter(name => name !== 'total');
const shown = (section: string) => prefs.sections.includes(section);
function filterStatus(status: typeof metrics[number]) {
 prefs.status = status === 'total' || status === prefs.status ? '' : status;
}
if (prefs.status && !statuses.includes(prefs.status as ReadingStatus)) prefs.status = '';
const search = ref(''); const data = ref<MeasurementOverview | null>(null); const loading = ref(false); const error = ref('');
const { sensor: history, open: openHistory, close: closeHistory } = useSensorHistoryRoute(fail); let sequence = 0;
const sitePage = async (search: string, page: number) => { const result = await locationsApi.list('sites', search, page); return { ...result, data: result.data.map(row => ({ id: row.id, name: row.name, detail: '' })) }; };
const typePage = async (search: string, page: number) => { const result = await measurementTypesApi.list(search, page); return { ...result, data: result.data.map(row => ({ id: row.id, name: row.name, detail: row.unit ?? '' })) }; };
const options = computed(() => [{ id: 'summary', label: t('insights.summary') }, { id: 'channels', label: t('insights.measurements') }, { id: 'health', label: t('insights.health') }]);
const visible = computed(() => options.value.some(option => shown(option.id)));
function fail(cause: unknown) { error.value = 'auth.errors.requestFailed'; if (cause instanceof ApiError && [401, 403].includes(cause.status)) { data.value = null; history.value = null; emit('accessLost', cause); } }
async function load(page = 1) {
 const current = ++sequence; loading.value = true; error.value = '';
 try {
  const filters: Record<string, string> = { per_page: String(pageSize.value), sort: sort.value, search: search.value, page: String(page), ...(prefs.site ? { site_id: prefs.site } : {}), ...(prefs.type ? { measurement_type_id: prefs.type } : {}), ...(prefs.status ? { status: prefs.status } : {}), pinned_only: prefs.pinnedOnly ? '1' : '0' };
  const result = await insightsApi.measurements(filters, prefs.pins);
  if (current !== sequence) return;
  if (page > result.meta.last_page) { void collectionQuery.go(result.meta.last_page); return; }
  data.value = result;
 } catch (cause) { if (current === sequence) { data.value = null; fail(cause); } }
 finally { if (current === sequence) loading.value = false; }
}
function pin(id: string) { prefs.pins = prefs.pins.includes(id) ? prefs.pins.filter(value => value !== id) : [...prefs.pins, id].slice(-100); }
function switchReading(row: MeasurementOverview['data'][number]): PlantMeasurement {
 return { sensorId: row.sensor.id, sensorName: row.sensor.name, device: row.sensor.device, measurementType: row.sensor.measurementType,
  switchControl: row.sensor.switchControl, value: row.latest?.value ?? null, unit: row.latest?.unit ?? null,
  observedAt: row.latest?.observedAt ?? null, isEnabled: row.sensor.isEnabled, isStale: row.status === 'stale' };
}
function value(row: MeasurementOverview['data'][number]) { return row.latest ? new Intl.NumberFormat(locale.value, { maximumFractionDigits: row.sensor.measurementType.decimalPlaces }).format(Number(row.latest.value)) : '—'; }
const healthLabels = computed(() => statuses.map(status => t(`insights.${status}`)));
const healthSeries = computed(() => [{ label: t('insights.total'), values: statuses.map(status => data.value?.summary[status] ?? 0) }]);
const collectionQuery = useCollectionQuery({ paths: ['/measurements'], fields: { q: queryField.text(search), site: queryField.identifier(toRef(prefs, 'site')), type: queryField.identifier(toRef(prefs, 'type')), status: queryField.choice(toRef(prefs, 'status'), ['', ...statuses]), favorites: queryField.boolean(toRef(prefs, 'pinnedOnly')), sort: queryField.choice(sort, sortOptions.measurements) }, pageSize, load: target => load(target) });
watch(() => prefs.pins, () => { if (prefs.pinnedOnly) collectionQuery.apply(); });
onMounted(() => { void load(collectionQuery.page.value); }); onUnmounted(() => { sequence++; });
</script>
<template>
 <Card class="insight-workspace insights-page" data-testid="measurement-workspace">
  <template #header>
   <div class="card-heading-block">
    <div class="insight-heading">
     <PageTitle icon="chart">{{ t('insights.measurements') }}</PageTitle>
     <div class="insight-actions">
      <InsightOptions v-model="prefs.sections" :options="options" />
      <ListActionButton icon="refresh" :label="t('insights.refresh')" :loading="loading" @click="collectionQuery.apply()" />
      <ListActionButton v-if="!embedded" icon="close" :label="t('insights.close')" @click="emit('close')" />
     </div>
    </div>
    <div class="card-subtitle">{{ t('insights.measurementHelp') }}</div>
   </div>
  </template>

  <Message v-if="error" type="error" closable role="alert">{{ t(error) }}</Message>
  <div v-if="data && shown('summary')" class="measurement-summary" :aria-busy="loading">
   <div class="insight-metrics" :aria-label="t('insights.status')" role="group">
    <button v-for="status in metrics" :key="status" type="button" class="insight-metric" :class="status"
     :aria-pressed="prefs.status === (status === 'total' ? '' : status)" @click="filterStatus(status)">
     <span><AppIcon :name="statusIcons[status]" />{{ t(`insights.${status}`) }}</span>
     <strong>{{ data.summary[status].toLocaleString(locale) }}</strong>
    </button>
   </div>
  </div>

  <form class="search-filters" @submit.prevent="collectionQuery.apply()">
   <div class="filter-primary">
    <div class="filter-field">
     <label for="measurement-search">{{ t('insights.search') }}</label>
     <InputText placeholder="" v-model:value="search" :input-props="{ id: 'measurement-search', type: 'search' }" />
    </div>
    <SortSelect v-model="sort" :options="sortOptions.measurements" />
   </div>
   <FilterPanel scope="measurements" :active="activeFilters">
    <ReferenceSelect v-model="prefs.site" :label="t('insights.site')" :placeholder="t('insights.allSites')" :fetch-page="sitePage" @access-lost="emit('accessLost', $event)" />
    <ReferenceSelect v-model="prefs.type" :label="t('insights.type')" :placeholder="t('insights.allTypes')" :fetch-page="typePage" @access-lost="emit('accessLost', $event)" />
    <div class="filter-field">
     <label for="measurement-status">{{ t('insights.status') }}</label>
     <select id="measurement-status" v-model="prefs.status" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }">
      <option value="">{{ t('insights.allStatuses') }}</option>
      <option v-for="status in statuses" :key="status" :value="status">{{ t(`insights.${status}`) }}</option>
     </select>
    </div>
    <div class="filter-field">
     <label for="measurement-favorites">{{ t('insights.view') }}</label>
     <select id="measurement-favorites" v-model="prefs.pinnedOnly" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }">
      <option :value="false">{{ t('insights.allChannels') }}</option>
      <option :value="true">{{ t('insights.pinned') }}</option>
     </select>
    </div>
   </FilterPanel>
   <ResetFilters @reset="Object.assign(prefs, { site: '', type: '', status: '', pinnedOnly: false }); search = ''; sort = 'name_asc'" />
  </form>
  <p v-if="loading" role="status" class="insight-help">{{ t('insights.loading') }}</p>
  <div v-else-if="data && !visible" class="resource-empty">
   <AppIcon name="eyeOff" /><span>{{ t('insights.hidden') }}</span>
   <button type="button" class="insight-link" @click="prefs.sections = options.map(option => option.id)">{{ t('insights.showAll') }}</button>
  </div>
  <section v-else-if="data && shown('channels')" class="insight-panel">
   <h3 class="insight-title"><AppIcon name="sensor" />{{ t('insights.latestReadings') }}</h3>
   <div v-if="data.data.length" class="reading-list">
    <article v-for="row in data.data" :key="row.sensor.id" class="channel-row">
     <component :is="row.sensor.measurementType.nature === 'binary' ? 'div' : 'button'"
      :type="row.sensor.measurementType.nature === 'binary' ? undefined : 'button'" class="channel-open"
      :aria-label="row.sensor.measurementType.nature === 'binary' ? undefined : t('insights.historyFor', { name: row.sensor.name })"
      :aria-describedby="row.sensor.measurementType.nature === 'binary' ? undefined : `reading-${row.sensor.id}`"
      @click="row.sensor.measurementType.nature !== 'binary' && openHistory(row.sensor)">
      <span class="channel-name">
       <strong><AppIcon :name="measurementNatureIcon(row.sensor.measurementType.nature)" />{{ row.sensor.name }}</strong>
       <small><AppIcon :name="assetCategoryIcon(row.sensor.device.category)" />{{ row.sensor.device.name }} · {{ row.sensor.measurementType.name }}</small>
      </span>
      <span class="channel-value" :id="`reading-${row.sensor.id}`">
       <ChannelSwitchTag v-if="row.sensor.measurementType.nature === 'binary'" :reading="switchReading(row)" @access-lost="fail" />
       <template v-else>
        <strong>{{ value(row) }} <small v-if="row.latest">{{ row.latest.unit }}</small></strong>
        <NTag :type="row.status === 'fresh' ? 'success' : row.status === 'stale' || row.status === 'missing' ? 'warning' : 'default'">
         <AppIcon :name="statusIcons[row.status]" />{{ t(`insights.${row.status}`) }}
        </NTag>
        <MeasurementQuality v-if="row.latest" :quality="row.latest.quality" />
       </template>
       <time v-if="row.latest" :datetime="row.latest.observedAt">{{ formatDateTime(row.latest.observedAt, locale) }}</time>
      </span>
      <AppIcon v-if="row.sensor.measurementType.nature !== 'binary'" name="chart" class="history-icon" />
     </component>
     <ListActionButton :icon="prefs.pins.includes(row.sensor.id) ? 'starFilled' : 'star'"
      :label="t(prefs.pins.includes(row.sensor.id) ? 'insights.unpin' : 'insights.pin')"
      :aria-pressed="prefs.pins.includes(row.sensor.id)" @click="pin(row.sensor.id)" />
     <DeviceAssignment :device="row.sensor.device" />
    </article>
   </div>
   <div v-else class="resource-empty" role="status"><AppIcon :name="prefs.pinnedOnly ? 'star' : 'sensor'" />{{ t('insights.empty') }}</div>
   <CollectionPagination v-model:page-size="pageSize" :page="data.meta.current_page" :last-page="data.meta.last_page"
    :total="data.meta.total" :disabled="loading" @page="collectionQuery.go($event)" />
  </section>
  <section v-if="data && shown('health')" class="insight-panel sensor-health" :aria-busy="loading">
   <h3 class="insight-title"><AppIcon name="monitor" />{{ t('insights.health') }}</h3>
   <div v-if="data.summary.total" class="health-breakdown">
    <InsightChart type="doughnut" :label="t('insights.health')" :labels="healthLabels" :series="healthSeries"
     :slice-colors="['success', 'warning', 'danger', 'info', 'muted']" />
    <p class="insight-help">{{ t('insights.healthHelp') }} {{ t('insights.outdatedHelp') }}</p>
   </div>
   <div v-else class="resource-empty"><AppIcon name="sensor" />{{ t('insights.empty') }}</div>
  </section>
  <p v-if="data && !loading && visible" class="insight-stamp"><AppIcon name="clock" />{{ t('insights.updated', { date: formatDateTime(data.generatedAt, locale) }) }}</p>
  <SensorHistory v-if="history" :sensor-id="history.id" :name="history.name" @close="closeHistory" @access-lost="fail" />
 </Card>
</template>
<style scoped>
.measurement-summary { container-type: inline-size; }
.measurement-summary .insight-metrics { grid-template-columns: repeat(6, minmax(0, 1fr)); margin: 0; }
.measurement-summary .insight-metric { justify-content: space-between; padding: var(--space-2); }
.measurement-summary .insight-metric > span { min-width: 0; overflow-wrap: anywhere; }
.measurement-summary .insight-metric strong { font-size: 1.15rem; }
@container (max-width: 52rem) {
 .measurement-summary .insight-metrics { grid-template-columns: repeat(3, minmax(0, 1fr)); }
 .measurement-summary .insight-metric { flex-direction: row; align-items: center; min-height: var(--app-control-height); }
}
@container (max-width: 34rem) {
 .measurement-summary .insight-metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
.measurement-summary .insight-metric.fresh svg { color: var(--theme-success); }
.measurement-summary .insight-metric.stale svg { color: var(--theme-warning); }
.measurement-summary .insight-metric.missing svg { color: var(--theme-danger); }
.measurement-summary .insight-metric.unknown svg { color: var(--theme-info); }
.sensor-health { margin-block-start: var(--ui-content-gap); }
.health-breakdown { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 20rem), 1fr)); align-items: center; gap: var(--ui-content-gap); }
.health-breakdown .insight-help { margin: 0; }
.reading-list { margin-top: var(--space-2); container-type: inline-size; }
.channel-row {
 display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center;
 gap: var(--space-1) var(--ui-control-gap); padding-block: var(--space-2);
}
.channel-row + .channel-row { border-block-start: 1px solid var(--theme-border); }
.channel-row .device-assignment { grid-column: 1 / -1; display: flex; flex-wrap: wrap; gap: var(--space-1) var(--ui-grid-gap); padding-inline: var(--space-1); }
.channel-row .device-assignment :deep(.assignment-row) { max-width: 100%; }
.channel-row .list-action-button[aria-pressed="true"] { color: var(--theme-warning); }
.channel-open {
 display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) auto; align-items: center; gap: var(--ui-control-gap);
 min-width: 0; border: 0; border-radius: .5rem; background: transparent; padding: var(--space-1); font: inherit; color: inherit; text-align: start;
}
button.channel-open { cursor: pointer; }
button.channel-open:hover { background: var(--theme-subtle); }
.channel-name { display: grid; gap: var(--space-1); min-width: 0; overflow-wrap: anywhere; }
.channel-name strong, .channel-name small, .channel-value { display: flex; align-items: center; gap: var(--ui-icon-gap); }
.channel-name strong { font-size: .85rem; }
.channel-name svg, .history-icon { width: 1rem; height: 1rem; flex-shrink: 0; }
.history-icon { color: var(--theme-muted); }
.channel-name small, .channel-value time { color: var(--theme-muted); font-size: .72rem; }
.channel-value { flex-wrap: wrap; justify-content: end; min-width: 0; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; }
.channel-value time { width: 100%; text-align: end; }
.channel-value strong { font-size: 1.05rem; }
.channel-value strong small { font-weight: 400; font-size: .75rem; }
@container (max-width: 38rem) {
 .channel-row { align-items: start; }
 .channel-open { grid-template-columns: minmax(0, 1fr) auto; }
 .channel-value { grid-row: 2; grid-column: 1 / -1; justify-content: start; }
 .channel-value time { text-align: start; }
}
</style>
