<script setup lang="ts">
import SourceInterruptions from '../../components/SourceInterruptions.vue';
import { useOperationsMessages } from '../../lib/operations-messages';
import AppSwitch from '../../components/AppSwitch.vue';
import { RouterLink } from 'vue-router';
import { panelPaths } from '../../router';
import DisclosureSummary from '../../components/DisclosureSummary.vue';
import { useSensorHistoryRoute } from '../../lib/sensor-history-route';
import { useCollectionPageSize } from '../../lib/collection-page-size';
import CollectionPagination from '../../components/CollectionPagination.vue';
import ResetFilters from '../../components/ResetFilters.vue';
import FilterPanel from '../../components/FilterPanel.vue';
import { useCollectionSort, sortOptions } from '../../lib/collection-sorting';
import SortSelect from '../../components/SortSelect.vue';
import { useRememberDisclosure } from '../../lib/disclosure-preferences';
import PageTitle from '../../components/PageTitle.vue';
import AppIcon from '../../components/AppIcon.vue';
import ResourceCard from '../../components/ResourceCard.vue';
import { NTag as Tag } from 'naive-ui';
import { queryField, useCollectionQuery } from '../../lib/collection-query';
import SensorHistory from '../../components/SensorHistory.vue';
import ListActionButton from '../../components/ListActionButton.vue';
import { formatDateTime } from '../../lib/date-time';
import { computed, defineAsyncComponent, onMounted, onUnmounted, reactive, ref, toRef } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton as Button } from 'naive-ui';
import { NCard as Card } from 'naive-ui';
import { NInput as InputText } from 'naive-ui';
import Message from '../../components/AppMessage.vue';
import { ApiError } from '../../api/auth';
import { sourceDiagnosticsApi, type DiagnosticSource, type SourceDiagnostics, type SourceFilters } from '../../api/sourceDiagnostics';
import en from '../../locales/en/source-diagnostics.json';
import fr from '../../locales/fr/source-diagnostics.json';
import mqttEn from '../../locales/en/mqtt.json';
import mqttFr from '../../locales/fr/mqtt.json';
import measurementsEn from '../../locales/en/measurements.json';
import measurementsFr from '../../locales/fr/measurements.json';
import homebridgeEn from '../../locales/en/homebridge.json';
import homebridgeFr from '../../locales/fr/homebridge.json';
const vRememberDisclosure = useRememberDisclosure('SourceDiagnostics');
const pageSize = useCollectionPageSize('sources');
defineProps<{ embedded?: boolean }>();
const emit = defineEmits<{ close: []; readings: [sensorId: string]; accessLost: [cause: ApiError] }>();
const { t, te, locale, mergeLocaleMessage } = useI18n({ useScope: 'global' });
useOperationsMessages();
mergeLocaleMessage('en', { sourceDiagnostics: en, measurements: measurementsEn, homebridge: homebridgeEn, mqtt: mqttEn }); mergeLocaleMessage('fr', { sourceDiagnostics: fr, measurements: measurementsFr, homebridge: homebridgeFr, mqtt: mqttFr });
const { sensor: readingSensor, open: openHistory, close: closeHistory } = useSensorHistoryRoute(cause => { error.value = 'auth.errors.requestFailed'; if (cause instanceof ApiError && [401, 403].includes(cause.status)) emit('accessLost', cause); });
const sort = useCollectionSort('sources', sortOptions.sources);
const SourceIncidentDialog = defineAsyncComponent(() => import('../../components/SourceIncidentDialog.vue'));
const incident = ref<DiagnosticSource | null>(null);
function incidentHistory() {
 if (!incident.value) return;
 const { sensorId, sensorName } = incident.value;
 incident.value = null;
 openHistory({ id: sensorId, name: sensorName });
}
const issuesOnly = ref(false);
const filters = reactive({ sort, search: '', kind: '' as SourceFilters['kind'], state: '' as SourceFilters['state'], freshness: '' as SourceFilters['freshness'] });
const data = ref<SourceDiagnostics | null>(null); const error = ref(''); const loading = ref(false); let sequence = 0;
const kinds = ['home_assistant', 'homebridge', 'http', 'mqtt'] as const; const states = ['enabled', 'paused', 'sensor_disabled', 'device_retired', 'credential_invalid', 'source_unavailable'] as const; const freshnesses = ['fresh', 'stale', 'missing', 'unknown'] as const;
const sourcePaths = { home_assistant: panelPaths.ha, homebridge: panelPaths.homebridge, mqtt: panelPaths.mqtt, http: panelPaths.http };
function integrationLink(source: DiagnosticSource) {
 const key = source.kind === 'home_assistant' || source.kind === 'homebridge' ? 'links.q' : 'q';
 return { path: sourcePaths[source.kind], query: { [key]: source.sensorName } };
}
const filterChips = computed(() => [
 ...(filters.kind ? [{ label: t(`sourceDiagnostics.kinds.${filters.kind}`), clear: () => { filters.kind = ''; } }] : []),
 ...(filters.state ? [{ label: t(`sourceDiagnostics.states.${filters.state}`), clear: () => { filters.state = ''; } }] : []),
 ...(filters.freshness ? [{ label: t(`sourceDiagnostics.freshnesses.${filters.freshness}`), clear: () => { filters.freshness = ''; } }] : []),
]);
function resetFilters() {
 issuesOnly.value = false;
 Object.assign(filters, { search: '', kind: '', state: '', freshness: '', sort: sortOptions.sources[0] });
}
const stateHelp = {
 paused: 'paused', sensor_disabled: 'sensorDisabled', device_retired: 'deviceRetired',
 credential_invalid: 'credential', source_unavailable: 'mqtt',
} as const;
function troubleshooting(source: DiagnosticSource) {
 if (source.state !== 'enabled') return stateHelp[source.state];
 if (source.lastError) {
  const code = source.lastError.split('.').at(-1);
  if (code === 'entityMissing' || code === 'instanceChanged') return 'entity';
  if (code === 'invalidSample' || code === 'invalidValue' || code === 'unitMismatch' || code === 'invalidTime') return 'payload';
  if (code === 'sampleConflict') return 'conflict';
  return source.kind === 'mqtt' ? 'mqtt' : 'collection';
 }
 if (source.hasUnknownError) return source.kind === 'mqtt' ? 'mqtt' : 'collection';
 if (!['missing', 'stale'].includes(source.freshness)) return null;
 if (source.kind === 'http') return 'sender';
 if (source.kind === 'mqtt') return 'mqtt';
 const collection = source.lastSuccessAt ? Date.parse(source.lastSuccessAt) : 0;
 const reading = source.lastObservedAt ? Date.parse(source.lastObservedAt) : 0;
 return collection > reading ? 'reading' : 'collection';
}
function date(value: string | null) { return value ? formatDateTime(value, locale.value) : t('sourceDiagnostics.never'); }
function sourceError(code: string, kind: string) { const translated = kind === 'homebridge' ? code.replace('measurements.', 'homebridge.') : code; return te(translated) ? translated : code; }
function key(value: string) { return /^(auth|sourceDiagnostics)\.(errors|validation)\.[A-Za-z]+$/.test(value) && te(value) ? value : 'auth.errors.requestFailed'; }
async function load(page = 1) {
 const current = ++sequence; loading.value = true; error.value = ''; data.value = null;
 try { const result = await sourceDiagnosticsApi.read({ per_page: String(pageSize.value), ...filters, search: filters.search.trim(), ...(issuesOnly.value ? { issues_only: '1' } : {}) }, page); if (current === sequence) data.value = result; }
 catch (cause) {
  if (current !== sequence) return;
  error.value = key(cause instanceof ApiError ? Object.values(cause.fields).flat()[0] ?? cause.code : 'auth.errors.requestFailed');
  if (cause instanceof ApiError && (cause.status === 401 || cause.status === 403)) emit('accessLost', cause);
 } finally { if (current === sequence) loading.value = false; }
}
onMounted(() => load(collectionQuery.page.value)); onUnmounted(() => { sequence++; data.value = null; });
const collectionQuery = useCollectionQuery({ paths: ['/diagnostics'], fields: { issues: queryField.boolean(issuesOnly), q: queryField.text(toRef(filters, 'search')), kind: queryField.choice(toRef(filters, 'kind'), ['', ...kinds]), state: queryField.choice(toRef(filters, 'state'), ['', ...states]), freshness: queryField.choice(toRef(filters, 'freshness'), ['', 'silent', ...freshnesses]), sort: queryField.choice(toRef(filters, 'sort'), sortOptions.sources) }, pageSize, load: target => load(target) });
const applyFilters = collectionQuery.apply;
</script>
<template><Card class="operational-page integration-page diagnostics-card"><template #header><div class="card-heading-block"><div class="page-heading"><div class="heading"><PageTitle icon="diagnostics">{{ t('sourceDiagnostics.title') }}</PageTitle><Button v-if="!embedded" :aria-label="t('sourceDiagnostics.back')" type="default" @click="emit('close')" :title="t('sourceDiagnostics.back')" class="list-action-button"><template #icon><AppIcon name="arrowLeft" /></template></Button></div><div class="page-actions"><ListActionButton icon="refresh" :label="t('sourceDiagnostics.refresh')" severity="secondary" :disabled="loading" @click="load(data?.meta.current_page ?? 1)" /></div></div><div class="card-subtitle">{{ t('sourceDiagnostics.description') }}</div></div></template>

  <template #default><Message v-if="error" closable type="error" role="alert">{{ t(error) }}</Message>

   <div class="diagnostic-overview">
    <AppSwitch v-model="issuesOnly">{{ t('operations.diagnostics.issuesOnly') }}</AppSwitch>
    <div v-if="data" class="diagnostic-counts" :title="t('sourceDiagnostics.summaryHelp')">
     <Tag :type="data.summary.issues ? 'warning' : 'default'">{{ data.summary.issues }} / <span data-testid="source-total">{{ data.summary.total }}</span></Tag>
    </div>
   </div>
   <form class="filters search-filters" @submit.prevent="applyFilters">
    <div class="filter-primary">
     <div class="field filter-field">
      <label for="diagnostics-search">{{ t('sourceDiagnostics.search') }}</label>
      <InputText placeholder="" v-model:value="filters.search" maxlength="120" :input-props="{ id: 'diagnostics-search' }" />
     </div>
     <SortSelect v-model="filters.sort" :options="sortOptions.sources" />
    </div>
    <FilterPanel scope="diagnostics" :chips="filterChips">
     <div class="field filter-field">
      <label for="diagnostics-kind">{{ t('sourceDiagnostics.kind') }}</label>
      <select v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }" id="diagnostics-kind" v-model="filters.kind">
       <option value="">{{ t('sourceDiagnostics.all') }}</option>
       <option v-for="kind in kinds" :key="kind" :value="kind">{{ t(`sourceDiagnostics.kinds.${kind}`) }}</option>
      </select>
     </div>
     <div class="field filter-field">
      <label for="diagnostics-state">{{ t('sourceDiagnostics.state') }}</label>
      <select v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }" id="diagnostics-state" v-model="filters.state">
       <option value="">{{ t('sourceDiagnostics.all') }}</option>
       <option v-for="state in states" :key="state" :value="state">{{ t(`sourceDiagnostics.states.${state}`) }}</option>
      </select>
     </div>
     <div class="field filter-field">
      <label for="diagnostics-freshness">{{ t('sourceDiagnostics.freshness') }}</label>
      <select v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }" id="diagnostics-freshness" v-model="filters.freshness">
       <option value="">{{ t('sourceDiagnostics.all') }}</option>
       <option value="silent">{{ t('sourceDiagnostics.freshnesses.silent') }}</option>
       <option v-for="freshness in freshnesses" :key="freshness" :value="freshness">{{ t(`sourceDiagnostics.freshnesses.${freshness}`) }}</option>
      </select>
     </div>
    </FilterPanel>
    <ResetFilters @reset="resetFilters" />
   </form>
   <p v-if="loading" role="status">{{ t('sourceDiagnostics.loading') }}</p>
   <template v-if="data">
    <div v-if="!data.data.length" class="resource-empty" role="status">
     <AppIcon name="diagnostics" /><p>{{ t(issuesOnly && data.summary.total ? 'sourceDiagnostics.noIssues' : 'sourceDiagnostics.empty') }}</p>
    </div>
    <ul v-else class="source-list operational-list">
     <ResourceCard v-for="source in data.data" :key="`${source.kind}:${source.id}`"
      :icon="source.kind === 'home_assistant' ? 'homeassistant' : source.kind === 'homebridge' ? 'homebridge' : 'plug'"
      :eyebrow="source.deviceName" :tone="troubleshooting(source) && !['paused', 'device_retired'].includes(source.state) ? 'warning' : 'muted'">
      <template #title>{{ source.sensorName }}</template>
      <template #badge>
       <Tag :type="source.freshness === 'fresh' ? 'success' : source.freshness === 'stale' || source.freshness === 'missing' ? 'warning' : 'default'">
        {{ t(`sourceDiagnostics.freshnesses.${source.freshness}`) }}
       </Tag>
      </template>
      <p class="source-state">{{ t(`sourceDiagnostics.kinds.${source.kind}`) }} · {{ t(`sourceDiagnostics.states.${source.state}`) }}</p>
      <p v-if="source.credentialCurrent === false" class="operational-warning">{{ t('sourceDiagnostics.credentialInvalid') }}</p>
      <p v-if="source.lastError" class="operational-warning">{{ t('sourceDiagnostics.lastError') }} : {{ te(sourceError(source.lastError, source.kind)) ? t(sourceError(source.lastError, source.kind)) : t('sourceDiagnostics.unknownError') }}</p>
      <p v-else-if="source.hasUnknownError" class="operational-warning">{{ t('sourceDiagnostics.unknownError') }}</p>
      <aside v-if="troubleshooting(source)" class="diagnostic-next-step">
       <strong><AppIcon name="diagnostics" />{{ t('operations.diagnostics.next') }}</strong>
       <p>{{ t(`operations.diagnostics.steps.${troubleshooting(source)}`) }}</p>
       <RouterLink class="insight-link" :to="integrationLink(source)">{{ t('operations.diagnostics.openIntegration') }}</RouterLink>
      </aside>
      <dl class="resource-facts">
       <div><dt>{{ t('sourceDiagnostics.observed') }}</dt><dd>{{ date(source.lastObservedAt) }}</dd></div>
       <div><dt>{{ t('sourceDiagnostics.received') }}</dt><dd>{{ date(source.latestReceivedAt) }}</dd></div>
      </dl>
      <details class="source-details">
       <DisclosureSummary icon="clock" :level="3">{{ t('sourceDiagnostics.details') }}</DisclosureSummary>
       <dl class="resource-facts">
        <template v-if="['home_assistant', 'homebridge'].includes(source.kind)">
         <div><dt>{{ t('sourceDiagnostics.attempt') }}</dt><dd>{{ date(source.lastAttemptAt) }}</dd></div>
         <div><dt>{{ t('sourceDiagnostics.success') }}</dt><dd>{{ date(source.lastSuccessAt) }}</dd></div>
        </template>
        <div v-else class="resource-wide"><dt>{{ t('sourceDiagnostics.accepted') }}</dt><dd>{{ date(source.lastAcceptedAt) }}</dd></div>
       </dl>
       <p class="help">{{ t('sourceDiagnostics.activityHelp') }}</p>
      </details>
      <template #actions>
       <SourceInterruptions :key="source.kind + source.id" :source="source" />
       <ListActionButton v-if="troubleshooting(source)" icon="warning" :label="t('operations.diagnostics.incidentFor', { name: source.sensorName })" @click="incident = source" />
       <ListActionButton icon="clock" :label="t('sourceDiagnostics.history', { name: source.sensorName })" @click="openHistory({ id: source.sensorId, name: source.sensorName })" />
      </template>
     </ResourceCard>
    </ul>
    <CollectionPagination v-model:page-size="pageSize" :page="data.meta.current_page" :last-page="data.meta.last_page"
     :total="data.meta.total" :disabled="loading" :label="t('sourceDiagnostics.pagination')" :previous-label="t('sourceDiagnostics.previous')"
     :next-label="t('sourceDiagnostics.next')" @page="collectionQuery.go($event)" />
    <details v-remember-disclosure="'diagnostic-summary'" class="operational-help">
     <DisclosureSummary icon="diagnostics">{{ t('sourceDiagnostics.overview') }}</DisclosureSummary>
     <p class="diagnostic-as-of"><AppIcon name="clock" />{{ t('sourceDiagnostics.asOf', { date: date(data.asOf) }) }}</p>
     <section :aria-label="t('sourceDiagnostics.summary')">
      <h3>{{ t('sourceDiagnostics.summary') }}</h3>
      <dl class="insight-metrics">
       <div class="insight-metric" v-for="kind in kinds" :key="kind">
        <dt>{{ t(`sourceDiagnostics.kinds.${kind}`) }}</dt>
        <dd>{{ data.summary[kind === 'home_assistant' ? 'homeAssistant' : kind] }}</dd>
       </div>
      </dl>
     </section>
     <section :aria-label="t('sourceDiagnostics.configuration')">
      <h3>{{ t('sourceDiagnostics.configuration') }}</h3>
      <dl class="insight-metrics"><div class="insight-metric" v-for="state in states" :key="state"><dt>{{ t(`sourceDiagnostics.states.${state}`) }}</dt><dd>{{ data.summary.states[state] }}</dd></div></dl>
     </section>
     <section :aria-label="t('sourceDiagnostics.readingSummary')">
      <h3>{{ t('sourceDiagnostics.readingSummary') }}</h3>
      <dl class="insight-metrics"><div class="insight-metric" v-for="freshness in freshnesses" :key="freshness"><dt>{{ t(`sourceDiagnostics.freshnesses.${freshness}`) }}</dt><dd>{{ data.summary.readings[freshness] }}</dd></div></dl>
     </section>
     <p class="help">{{ t('sourceDiagnostics.summaryHelp') }}</p>
     <p class="help">{{ t('sourceDiagnostics.freshnessHelp') }}</p>
    </details>
   </template>
  </template>
 </Card>
 <SourceIncidentDialog v-if="incident" :key="incident.id" :source="incident"
  :error-text="incident.lastError && te(sourceError(incident.lastError, incident.kind)) ? t(sourceError(incident.lastError, incident.kind)) : incident.hasUnknownError ? t('sourceDiagnostics.unknownError') : undefined"
  :advice="t(`operations.diagnostics.steps.${troubleshooting(incident)}`)" @close="incident = null" @history="incidentHistory" @access-lost="emit('accessLost', $event)" />
 <SensorHistory v-if="readingSensor" :sensor-id="readingSensor.id" :name="readingSensor.name" @close="closeHistory" @access-lost="readingSensor = null; emit('accessLost', $event)" /></template>
<style scoped>
.diagnostic-next-step { padding: var(--ui-card-inset); background: var(--theme-subtle); border-radius: .65rem; font-size: .8rem; }
.diagnostic-next-step strong { display: flex; align-items: center; gap: var(--ui-icon-gap); }
.diagnostic-next-step svg { inline-size: 1rem; block-size: 1rem; }
.diagnostic-next-step p { margin: var(--space-1-5) 0; }
.diagnostic-overview { display: flex; flex-wrap: wrap; align-items: center; gap: var(--ui-control-gap); font-size: .85rem; font-weight: 600; }
.diagnostic-counts { font-variant-numeric: tabular-nums; }
.source-state { color: var(--theme-muted); }
.source-list .source-details .resource-facts { margin-block: var(--ui-content-gap); }
.diagnostic-as-of { display: flex; flex-wrap: wrap; align-items: center; gap: var(--ui-icon-gap); margin: var(--space-3) 0; color: var(--theme-muted); font-size: .75rem; }
.diagnostic-as-of svg { width: 1rem; height: 1rem; }
.operational-help section { margin-top: var(--ui-content-gap); }
.operational-help h3 { margin: 0; font-size: .85rem; }
.help { color: var(--theme-muted); font-size: .75rem; line-height: 1.6; }
</style>
