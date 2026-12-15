<script setup lang="ts">
import { onMounted, onScopeDispose, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import DetailDialog from './DetailDialog.vue';
import AppIcon from './AppIcon.vue';
import AppMessage from './AppMessage.vue';
import CollectionPagination from './CollectionPagination.vue';
import { alertsApi, type AlertEpisode } from '../api/alerts';
import { ApiError } from '../api/auth';
import { insightsApi } from '../api/insights';
import type { Measurement } from '../api/measurements';
import type { DiagnosticSource } from '../api/sourceDiagnostics';
import type { Page } from '../api/types';
import { formatDateTime } from '../lib/date-time';

const props = defineProps<{ source: DiagnosticSource; errorText?: string; advice?: string }>();
const emit = defineEmits<{ close: []; history: []; accessLost: [cause: ApiError] }>();
const { t, locale } = useI18n();
const latest = ref<Measurement | null>(null);
const history = ref<Page<AlertEpisode> | null>(null);
const loadingReading = ref(true);
const loadingHistory = ref(true);
const readingError = ref(false);
const historyError = ref(false);
let request = 0;
let alive = true;

function accessLost(cause: unknown) {
 if (cause instanceof ApiError && cause.status === 401) emit('accessLost', cause);
}

async function loadReading() {
 try {
  const overview = await insightsApi.measurements({ per_page: '1', pinned_only: '1' }, [props.source.sensorId]);
  if (alive) latest.value = overview.data.find(row => row.sensor.id === props.source.sensorId)?.latest ?? null;
 } catch (cause) {
  if (alive) { readingError.value = true; accessLost(cause); }
 } finally {
  if (alive) loadingReading.value = false;
 }
}

async function loadHistory(page = 1) {
 const current = ++request;
 loadingHistory.value = true;
 historyError.value = false;
 try {
  const episodes = await alertsApi.list({ sensor_id: props.source.sensorId, state: 'all', per_page: '5' }, page);
  if (alive && current === request) history.value = episodes;
 } catch (cause) {
  if (alive && current === request) { historyError.value = true; accessLost(cause); }
 } finally {
  if (alive && current === request) loadingHistory.value = false;
 }
}

onMounted(() => { void loadReading(); void loadHistory(); });
onScopeDispose(() => { alive = false; });
</script>

<template>
 <DetailDialog module icon="warning" :title="t('operations.diagnostics.incidentFor', { name: source.sensorName })" :close-label="t('actions.close')" @close="emit('close')">
  <div class="operations-section">
   <section class="operations-section insight-panel">
    <h3><AppIcon name="sensor" />{{ t('operations.diagnostics.latestReading') }}</h3>
    <p v-if="loadingReading" role="status">{{ t('insights.loading') }}</p>
    <AppMessage v-else-if="readingError" type="error">{{ t('auth.errors.requestFailed') }}</AppMessage>
    <p v-else-if="latest"><strong>{{ Number(latest.value).toLocaleString(locale, { maximumFractionDigits: 9 }) }} {{ latest.unit }}</strong> · <time :datetime="latest.observedAt">{{ formatDateTime(latest.observedAt, locale) }}</time></p>
    <p v-else>{{ t('sourceDiagnostics.freshnesses.missing') }}</p>
    <button type="button" class="insight-link" @click="emit('history')">{{ t('operations.diagnostics.openHistory') }}</button>
   </section>
   <section class="operations-section insight-panel">
    <h3><AppIcon name="diagnostics" />{{ t('sourceDiagnostics.configuration') }}</h3>
    <p>{{ t(`sourceDiagnostics.states.${source.state}`) }} · {{ t(`sourceDiagnostics.freshnesses.${source.freshness}`) }}</p>
    <p v-if="errorText">{{ errorText }}</p>
    <p v-if="advice">{{ advice }}</p>
    <p v-if="source.lastAttemptAt">{{ t('sourceDiagnostics.attempt') }} · {{ formatDateTime(source.lastAttemptAt, locale) }}</p>
   </section>
   <section class="operations-section insight-panel">
    <h3><AppIcon name="warning" />{{ t('operations.diagnostics.relatedAlerts') }}</h3>
    <p v-if="loadingHistory" role="status">{{ t('insights.loading') }}</p>
    <AppMessage v-else-if="historyError" type="error">{{ t('auth.errors.requestFailed') }}</AppMessage>
    <p v-else-if="!history?.data.length">{{ t('operations.diagnostics.noAlerts') }}</p>
    <ul v-else class="operations-list">
     <li v-for="episode in history.data" :key="episode.id">
      <strong>{{ episode.rule.name }}</strong>
      <span>{{ t(episode.resolvedAt ? 'operations.diagnostics.resolved' : 'operations.diagnostics.active') }}</span>
      <time :datetime="episode.openedAt">{{ formatDateTime(episode.openedAt, locale) }}</time>
     </li>
    </ul>
    <CollectionPagination v-if="history && history.meta.last_page > 1" :page="history.meta.current_page" :last-page="history.meta.last_page" :total="history.meta.total" :disabled="loadingHistory" :label="t('operations.diagnostics.relatedAlerts')" @page="loadHistory" />
   </section>
  </div>
 </DetailDialog>
</template>

<style scoped>
.operations-section p { margin: 0; }
.insight-link { justify-self: start; }
</style>
