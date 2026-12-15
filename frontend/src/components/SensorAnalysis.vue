<script setup lang="ts">
import AppSwitch from './AppSwitch.vue';
import { comparePeriods, previousWindow } from '../lib/period-comparison';
import RecordQrButton from './RecordQrButton.vue';
import { toRef } from 'vue';
import { queryField, useCollectionQuery } from '../lib/collection-query';
import MeasurementQuality from './MeasurementQuality.vue';
import MeasurementOrigin from './MeasurementOrigin.vue';
import provenanceEn from '../locales/en/measurement-provenance.json';
import provenanceFr from '../locales/fr/measurement-provenance.json';
import DeviceAssignment from './DeviceAssignment.vue';
import DisclosureSummary from './DisclosureSummary.vue';
import { useCollectionPageSize } from '../lib/collection-page-size';
import CollectionPagination from './CollectionPagination.vue';
import ResetFilters from './ResetFilters.vue';
import { measurementNatureIcon } from '../lib/measurement-nature-icon';
import { computed, onUnmounted, ref, useId, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { NInput as InputText } from 'naive-ui';
import Message from './AppMessage.vue';
import ReferenceSelect from './ReferenceSelect.vue';
import InsightChart from './InsightChart.vue';
import SensorHeatmap from './SensorHeatmap.vue';
import InsightOptions from './InsightOptions.vue';
import AppIcon from './AppIcon.vue';
import ReportExportsDialog from './ReportExportsDialog.vue';
import ListActionButton from './ListActionButton.vue';
import { ApiError } from '../api/auth';
import { sensorsApi, type Sensor, type ReferenceOption } from '../api/sensors';
import { reportsApi, type SensorReport } from '../api/reports';
import { measurementsApi, type MeasurementPage } from '../api/measurements';
import type { Page } from '../api/types';
import { formatDateTime } from '../lib/date-time';
import { localDateInput, measurementWindow } from '../lib/measurement-window';
import { useInsightPreferences } from '../lib/insight-preferences';
import en from '../locales/en/reports.json';
import fr from '../locales/fr/reports.json';
const pageSize = useCollectionPageSize('sensor-history', 50);
const props = defineProps<{ sensorId: string }>();
const emit = defineEmits<{ accessLost: [cause: ApiError]; loaded: [sensor: Sensor] }>();
const { t, te, locale, mergeLocaleMessage } = useI18n({ useScope: 'global' });
mergeLocaleMessage('en', { measurementProvenance: provenanceEn }); mergeLocaleMessage('fr', { measurementProvenance: provenanceFr });
mergeLocaleMessage('en', { reports: en }); mergeLocaleMessage('fr', { reports: fr });
const id = useId();
const prefs = useInsightPreferences('analysis', { period: '7d', fromDate: '', toDate: '', chart: 'line', group: 'hour', sections: ['summary', 'trend', 'reliability', 'readings'] });
if (!['24h', '7d', '30d', 'custom'].includes(prefs.period)) prefs.period = '7d';
if (!['line', 'bar'].includes(prefs.chart)) prefs.chart = 'line';
if (!['hour', 'day'].includes(prefs.group)) prefs.group = 'hour';
const selectedId = computed(() => props.sensorId);
const compareId = ref('');
const showPrevious = ref(false);
const prior = ref<SensorReport | null>(null);
const periodError = ref('');
const thirdId = ref('');
const comparisonIds = computed(() => compareId.value ? [...new Set([compareId.value, thirdId.value].filter(id => id && id !== selectedId.value))] : []);
const from = ref(prefs.fromDate || localDateInput(new Date(Date.now() - 7 * 86400000))); const to = ref(prefs.toDate || localDateInput(new Date()));
const fromQuery = queryField.localDateTime(from); const toQuery = queryField.localDateTime(to);
const sensors = ref<Sensor[]>([]); const sensor = ref<Sensor | null>(null);
const report = ref<SensorReport | null>(null); const comparisons = ref<SensorReport[]>([]); const readings = ref<MeasurementPage | null>(null);
const exportReport = ref<SensorReport | null>(null);
const loading = ref(false); const tableLoading = ref(false); const error = ref('');
let sequence = 0; let tableSequence = 0;
const historyPage = ref(1); let loadedCriteria = '';
const criteria = () => JSON.stringify([selectedId.value, prefs.period, prefs.group, fromQuery.read(), toQuery.read(), comparisonIds.value]);
const sectionOptions = computed(() => ['summary', 'trend', 'reliability', 'readings'].map(id => ({ id, label: t(`insights.${id}`) })));
const shown = (section: string) => prefs.sections.includes(section);
function resetFilters() { showPrevious.value = false; prefs.period = '7d'; prefs.group = 'hour'; compareId.value = thirdId.value = ''; from.value = localDateInput(new Date(Date.now() - 7 * 86400000)); to.value = localDateInput(new Date()); }
function date(value: string | null) { return value ? formatDateTime(value, locale.value) : '—'; }
function value(input: string | number | null | undefined) { return input == null ? '—' : new Intl.NumberFormat(locale.value, { maximumFractionDigits: sensor.value?.measurementType.decimalPlaces ?? 2 }).format(Number(input)); }
function fail(cause: unknown) {
 const key = cause instanceof ApiError ? Object.values(cause.fields).flat()[0] ?? cause.code : '';
 error.value = /^(auth|reports|measurements)\.(errors|validation)\.[A-Za-z]+$/.test(key) && te(key) ? key : 'auth.errors.requestFailed';
 if (cause instanceof ApiError && [401, 403].includes(cause.status)) { sensor.value = null; report.value = null; comparisons.value = []; readings.value = null; emit('accessLost', cause); }
}
async function sensorPage(search: string, page: number): Promise<Page<ReferenceOption>> {
 const result = await sensorsApi.list(search, '', page);
 sensors.value = [...new Map([...sensors.value, ...result.data].map(row => [row.id, row])).values()];
 return { ...result, data: result.data.map(row => ({ id: row.id, name: row.name, detail: [row.device.name, row.measurementType.unit].filter(Boolean).join(' · ') })) };
}
function compatible(first: Sensor, second: Sensor) {
 const a = first.measurementType; const b = second.measurementType;
 return !!a.nature && a.nature === b.nature && a.unit === b.unit && (a.nature !== 'other' || a.id === b.id);
}
async function comparisonPage(search: string, page: number): Promise<Page<ReferenceOption>> {
 const result = await sensorPage(search, page);
 return { ...result, data: result.data.filter(row => { const candidate = sensors.value.find(s => s.id === row.id); return !!candidate && !!sensor.value && candidate.id !== selectedId.value && compatible(candidate, sensor.value); }) };
}

async function load() {
 const requestedCriteria = criteria();
 const current = ++sequence; tableSequence++; loading.value = false; tableLoading.value = false;
 report.value = null; comparisons.value = []; readings.value = null; error.value = '';
 if (!selectedId.value) { sensor.value = null; return; }
 const query = measurementWindow(prefs.period, fromQuery.read(), toQuery.read()); if (!query) { error.value = 'insights.rangeInvalid'; return; }
 query.group_by = prefs.group;
 loading.value = true;
 try {
  const [result, samples] = await Promise.all([reportsApi.show(selectedId.value, query), measurementsApi.readings(selectedId.value, { per_page: String(pageSize.value), date_from: query.date_from!, date_to: query.date_to! }, historyPage.value)]);
  if (current !== sequence) return;
  sensor.value = result.sensor; emit('loaded', result.sensor); report.value = result; readings.value = samples; loadedCriteria = requestedCriteria;
  if (comparisonIds.value.length) {
   const aligned = { date_from: result.window.from, date_to: result.window.to, as_of: result.window.asOf, group_by: result.window.groupBy };
   const others = await Promise.all(comparisonIds.value.map(id => reportsApi.show(id, aligned)));
   if (current !== sequence) return;
   comparisons.value = others.filter(other => compatible(other.sensor, result.sensor));
  }
 } catch (cause) { if (current === sequence) fail(cause); }
 finally { if (current === sequence) loading.value = false; }
}
async function page(number: number) {
 if (!report.value) return;
 const current = ++tableSequence; const parent = sequence; tableLoading.value = true;
 try {
  const result = await measurementsApi.readings(selectedId.value, { per_page: String(pageSize.value), date_from: report.value.window.from, date_to: report.value.window.to }, number);
  if (current === tableSequence && parent === sequence) readings.value = result;
 } catch (cause) { if (current === tableSequence && parent === sequence) fail(cause); }
 finally { if (current === tableSequence && parent === sequence) tableLoading.value = false; }
}
function download() { if (report.value && !loading.value) exportReport.value = report.value; }

const comparison = ref<ReturnType<typeof comparePeriods>>(null);
watch([showPrevious,report,comparisonIds],async ([enabled,base,other],_,onCleanup) => {
 let valid = true;
 onCleanup(() => { valid = false; });
 prior.value = null;
 comparison.value = null;
 periodError.value = '';
 if (!enabled || other.length || !base) return;
 const window = previousWindow(base.window);
 if (!window) { periodError.value = 'followUp.limit'; return; }
 try {
  const [present, previous] = await Promise.all([
   base.window.groupBy === 'hour' ? base : reportsApi.show(base.sensor.id,{date_from:base.window.from,date_to:base.window.to,as_of:base.window.asOf,group_by:'hour'}),
   reportsApi.show(base.sensor.id,window.query),
  ]);
  if (!valid) return;
  const aligned = compatible(present.sensor,base.sensor) && comparePeriods(present,previous,window.days,base.window.groupBy === 'day');
  if (!aligned) { periodError.value = 'followUp.error'; return; }
  prior.value = previous;
  comparison.value = aligned;
 } catch { if (valid) periodError.value = 'followUp.error'; }
});
const chartLabels = computed(() => prior.value && comparison.value ? comparison.value.points.map(p => date(p.at)) : report.value?.buckets.map(bucket => date(bucket.startAt)) ?? []);
const series = computed(() => prior.value && comparison.value && report.value ? [
 { label: report.value.sensor.name, values: comparison.value.points.map(p => p.value) },
 { label: t('followUp.baseline'), values: comparison.value.points.map(p => p.previous) },
] : report.value ? [report.value, ...comparisons.value].map((item, index, all) => ({
 label: all.some((other, i) => i !== index && other.sensor.name === item.sensor.name) ? [item.sensor.name, item.sensor.device.name].join(' · ') : item.sensor.name, values: item.buckets.map(bucket => bucket.mean === null ? null : Number(bucket.mean)),
})) : []);
const limits = computed(() => {
 const bounds = report.value?.thresholds;
 const unit = report.value?.sensor.measurementType.unit;
 return (['minimum', 'maximum'] as const).flatMap(bound => {
  const raw = bounds?.[bound];
  if (raw == null || !Number.isFinite(Number(raw))) return [];
  const label = [t(`reports.${bound}`), new Intl.NumberFormat(locale.value, { maximumFractionDigits: 9 }).format(Number(raw)), unit].filter(Boolean).join(' ');
  return [{ label, value: Number(raw), tone: bound === 'minimum' ? 'warning' as const : 'danger' as const }];
 });
});
const change = computed(() => report.value?.statistics.first && report.value.statistics.last ? Number(report.value.statistics.last.value) - Number(report.value.statistics.first.value) : null);
const populated = computed(() => !report.value?.buckets.length ? 0 : Math.round(report.value.buckets.filter(row => row.count > 0).length / report.value.buckets.length * 100));
watch([from, to], () => { prefs.fromDate = from.value; prefs.toDate = to.value; });
const historyQuery = useCollectionQuery({ prefix: 'history.', presentationKeys: ['chart'], fields: { period: queryField.choice(toRef(prefs, 'period'), ['24h', '7d', '30d', 'custom']), group: queryField.choice(toRef(prefs, 'group'), ['hour', 'day']), chart: queryField.choice(toRef(prefs, 'chart'), ['line', 'bar']), from: fromQuery, to: toQuery, compare: queryField.identifier(compareId), third: queryField.identifier(thirdId) }, page: historyPage, pageSize, load: target => { if (!report.value || loadedCriteria !== criteria()) return load(); if (readings.value?.meta.current_page !== target || readings.value.meta.per_page !== pageSize.value) return page(target); } });
watch(selectedId, () => { sensor.value = sensors.value.find(row => row.id === selectedId.value) ?? null; void load(); }, { immediate: true });
onUnmounted(() => { sequence++; tableSequence++; });


</script>
<template>
 <section class="insight-workspace" data-testid="sensor-analysis" :aria-busy="loading">
  <div class="insight-section-heading">
   <details v-if="sensor" class="sensor-context">
    <DisclosureSummary icon="device" :level="3">{{ sensor.device.name }} · {{ sensor.measurementType.name }}</DisclosureSummary>
    <DeviceAssignment :device="sensor.device" />
   </details>
   <div class="insight-actions sensor-history-actions">
    <RecordQrButton v-if="sensor && sensor.id === selectedId" :record="{ type: 'sensor', id: sensor.id, name: sensor.name }" :disabled="loading" />
    <InsightOptions v-model="prefs.sections" :options="sectionOptions" />
    <ListActionButton icon="download" :label="t('reports.download')" :disabled="!report || loading" @click="download" />
   </div>
  </div>
  <Message v-if="error" type="error" closable role="alert">{{ t(error) }} <ListActionButton icon="refresh" :label="t('actions.retry')" :loading="loading" :disabled="!selectedId" @click="load" /></Message>
  <div class="search-filters sensor-analysis-filters">
   <div class="sensor-filter-row">
    <div class="filter-field">
     <label :for="`${id}-period`">{{ t('insights.period') }}</label>
     <select :id="`${id}-period`" v-model="prefs.period" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }">
      <option v-for="period in ['24h','7d','30d','custom']" :key="period" :value="period">{{ t(`insights.${period}`) }}</option>
     </select>
    </div>
    <div class="filter-field">
     <label :for="`${id}-group`">{{ t('reports.group') }}</label>
     <select :id="`${id}-group`" v-model="prefs.group" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }">
      <option value="hour">{{ t('reports.hour') }}</option><option value="day">{{ t('reports.day') }}</option>
     </select>
    </div>
   </div>
   <div v-if="prefs.period === 'custom'" class="sensor-filter-row sensor-date-row">
    <div class="filter-field"><label :for="`${id}-from`">{{ t('reports.from') }}</label><InputText placeholder="" v-model:value="from" :input-props="{ id: `${id}-from`, type: 'datetime-local' }" /></div>
    <div class="filter-field"><label :for="`${id}-to`">{{ t('reports.to') }}</label><InputText placeholder="" v-model:value="to" :input-props="{ id: `${id}-to`, type: 'datetime-local' }" /></div>
   </div>
  </div>
  <p v-if="loading" role="status" class="insight-help">{{ t('insights.loading') }}</p>
  <p v-if="!selectedId" class="insight-empty">{{ t('insights.chooseChannel') }}</p>

  <template v-if="report">
   <dl v-if="shown('summary')" class="insight-metric sensor-latest">
    <dt><AppIcon :name="measurementNatureIcon(sensor?.measurementType.nature)" />{{ t('insights.latest') }}</dt>
    <dd>{{ value(readings?.summary.latest?.value) }} <small v-if="readings?.summary.latest">{{ sensor?.measurementType.unit }}</small></dd>
    <dd v-if="readings" class="latest-meta">
     <small>{{ date(readings.summary.latest?.observedAt ?? null) }}</small>
     <MeasurementQuality v-if="readings.summary.latest" :quality="readings.summary.latest.quality" />
     <span class="insight-status" :class="readings.summary.status">{{ t(`insights.${readings.summary.status}`) }}</span>
    </dd>
   </dl>
   <section v-if="shown('trend')" class="insight-panel sensor-trend">
    <div class="insight-section-heading">
     <h3>{{ t('insights.trend') }}</h3>
     <div class="chart-kind">
      <select v-model="prefs.chart" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }" :aria-label="t('insights.chartType')">
       <option value="line">{{ t('insights.line') }}</option><option value="bar">{{ t('insights.bar') }}</option>
      </select>
     </div>
    </div>
    <AppSwitch v-if="!comparisonIds.length" v-model="showPrevious">{{ t('followUp.compare') }}</AppSwitch>
    <template v-if="showPrevious && !comparisonIds.length">
     <small v-if="periodError" role="alert">{{ t(periodError) }}</small>
     <div v-else-if="prior && comparison" class="period-comparison" role="status">
      <small>{{ date(prior.window.from) }} → {{ date(prior.window.to) }}</small>
      <strong v-if="comparison.delta !== null">{{ t('followUp.delta') }} · {{ comparison.delta > 0 ? '+' : '' }}{{ value(comparison.delta) }} {{ report.sensor.measurementType.unit }}</strong>
      <span>{{ comparison.count ? t('followUp.aligned',{n:comparison.count}) : t('followUp.noPairs') }}</span>
     </div>
     <small v-else role="status">{{ t('followUp.busy') }}</small>
    </template>
    <InsightChart v-if="report.statistics.count || prior?.statistics.count || comparisons.some(row => row.statistics.count)" :label="limits.length ? t('reports.thresholdHelp', { name: report.sensor.name }) : t('insights.trendHelp')" :limits="limits" :labels="chartLabels" :series="series" :type="prefs.chart === 'bar' ? 'bar' : 'line'" :unit="sensor?.measurementType.unit" />
    <p v-else class="insight-empty">{{ t('insights.emptyTrend') }}</p>
    <SensorHeatmap v-if="report.window.groupBy === 'hour' && report.statistics.count" :report="report" />
   </section>
   <p class="insight-stamp">{{ date(report.window.from) }} → {{ date(report.window.to) }} · {{ t('reports.asOf') }} {{ date(report.window.asOf) }}</p>
  </template>
  <div class="search-filters sensor-analysis-filters">
   <ReferenceSelect v-if="sensor" :key="`${sensor.id}:${sensor.measurementType.unit}`" v-model="compareId" :exclude-ids="[thirdId]" @select="id => { if (!id) thirdId = '' }" :label="t('insights.compare')" :placeholder="t('insights.noComparison')" :fetch-page="comparisonPage" @access-lost="emit('accessLost', $event)" />
   <ReferenceSelect v-if="sensor && compareId" :key="sensor.id" v-model="thirdId" :exclude-ids="[compareId]" :label="t('reports.thirdSensor')" :placeholder="t('insights.noComparison')" :fetch-page="comparisonPage" @access-lost="emit('accessLost', $event)" />
   <div class="comparison-help">
    <p v-if="sensor" class="insight-help">{{ t('insights.comparisonHelp') }}</p>
    <ResetFilters @reset="resetFilters" />
   </div>
  </div>
  <template v-if="report">
   <dl v-if="shown('summary')" class="insight-metrics">
    <div v-for="metric in ['mean','minimum','maximum'] as const" :key="metric" class="insight-metric"><dt>{{ t(`reports.${metric}`) }}</dt><dd :data-testid="`report-${metric}`">{{ value(report.statistics[metric]) }} <small v-if="report.statistics.count">{{ sensor?.measurementType.unit }}</small></dd></div>
    <div class="insight-metric"><dt>{{ t('reports.count') }}</dt><dd data-testid="report-count">{{ report.statistics.count.toLocaleString(locale) }}</dd></div>
    <div class="insight-metric"><dt>{{ t('insights.change') }}</dt><dd>{{ change !== null && change > 0 ? '+' : '' }}{{ value(change) }} <small v-if="change !== null">{{ sensor?.measurementType.unit }}</small></dd></div>
   </dl>
   <div v-if="shown('reliability') || shown('readings')" class="insight-grid">
    <section v-if="shown('reliability')" class="insight-panel" :aria-label="t('insights.reliability')"><h3>{{ t('insights.reliability') }}</h3><dl class="insight-metrics"><div class="insight-metric"><dt>{{ t('insights.populated') }}</dt><dd>{{ populated }}%</dd></div><div class="insight-metric"><dt>{{ t('reports.largestGap') }}</dt><dd>{{ report.statistics.largestGapSeconds === null ? '—' : t('reports.seconds', { count: report.statistics.largestGapSeconds }) }}</dd></div></dl><p class="insight-help">{{ t('insights.intervalHelp') }}</p><p v-if="report.statistics.gapCount !== null" class="insight-help">{{ t('reports.gapCount', { count: report.statistics.gapCount, seconds: report.statistics.gapThresholdSeconds }) }}</p><p v-else class="insight-help">{{ t('reports.noInterval') }}</p><p class="insight-help">{{ t('insights.gapHelp') }}</p><dl class="insight-metrics"><div v-for="metric in ['overlapping','opened','resolved','activeAtEnd'] as const" :key="metric" class="insight-metric"><dt>{{ t(`reports.alertMetrics.${metric}`) }}</dt><dd>{{ report.alerts[metric] }}</dd></div></dl></section>
    <section v-if="shown('readings')" class="insight-panel" :class="{ 'insight-wide': !shown('reliability') }"><h3>{{ t('insights.readings') }}</h3><div v-if="readings?.data.length" class="insight-table-scroll"><table class="insight-table"><thead><tr><th>{{ t('insights.observed') }}</th><th>{{ sensor?.measurementType.unit ?? t('insights.latest') }}</th><th>{{ t('measurementProvenance.title') }}</th></tr></thead><tbody><tr v-for="reading in readings.data" :key="reading.id"><td>{{ date(reading.observedAt) }}</td><td>{{ value(reading.value) }} {{ reading.unit }}</td><td><MeasurementOrigin :reading="reading" /></td></tr></tbody></table></div><p v-else class="insight-empty">{{ t('insights.emptyTrend') }}</p><CollectionPagination v-model:page-size="pageSize" v-if="readings" :page="readings.meta.current_page" :last-page="readings.meta.last_page" :total="readings.meta.total" :disabled="tableLoading" :label="t('reports.pagination')" :previous-label="t('reports.previous')" :next-label="t('reports.next')" @page="historyQuery.go($event)" /></section></div></template>
  <ReportExportsDialog v-if="exportReport" :report="exportReport" @close="exportReport = null" @access-lost="fail" /></section></template>
<style scoped>
.period-comparison { display: flex; flex-wrap: wrap; align-items: baseline; gap: var(--space-2); padding: var(--space-2); border-radius: .6rem; background: var(--theme-subtle); font-size: .85rem; }
.chart-kind { width: 9rem; max-width: 100%; }
h3 { font-size: .95rem; margin: 0; }
.sensor-context { flex: 1 1 14rem; min-width: 0; }
.sensor-context .device-assignment { margin-block-start: var(--ui-content-gap); }
.sensor-latest, .sensor-latest .latest-meta, .comparison-help {
 display: flex; flex-flow: row wrap; align-items: center; gap: var(--ui-control-gap);
}
.sensor-latest { margin: 0; }
.sensor-latest .latest-meta { margin-inline-start: auto; font-size: .8rem; font-weight: 400; }
.sensor-trend { margin-block-start: var(--ui-content-gap); }
.comparison-help { grid-column: 1 / -1; justify-content: space-between; }
.comparison-help p { margin: 0; }
.comparison-help .filter-reset-row { margin-inline-start: auto; }
.sensor-analysis-filters > :is(.sensor-filter-row, .reference-select) { grid-column: 1 / -1; }
.sensor-filter-row { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); align-items: end; gap: var(--space-3); min-width: 0; }
.sensor-date-row { grid-template-columns: repeat(auto-fit, minmax(min(100%, 14rem), 1fr)); }
.sensor-history-actions { flex-wrap: nowrap; flex-shrink: 0; margin-inline-start: auto; }
</style>
