<script setup lang="ts">
import { onScopeDispose, ref, watch } from 'vue';
import { NTag } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import { ApiError } from '../api/auth';
import { assetsApi, type AssetCommand } from '../api/assets';
import type { Page } from '../api/types';
import { useCollectionPageSize } from '../lib/collection-page-size';
import { formatDateTime } from '../lib/date-time';
import { onDeviceCommand } from '../lib/device-readings';
import { useRememberDisclosure } from '../lib/disclosure-preferences';
import CollectionPagination from './CollectionPagination.vue';
import DisclosureSummary from './DisclosureSummary.vue';

const props = defineProps<{ assetId: string }>();
const emit = defineEmits<{ accessLost: [cause: ApiError] }>();
const { t, locale } = useI18n();
const pageSize = useCollectionPageSize('hardware-commands', 10);
const vRememberDisclosure = useRememberDisclosure('AssetCommandHistory');
const history = ref<Page<AssetCommand> | null>(null);
const loading = ref(false);
const failed = ref(false);
const colors = { pending: 'default', confirmed: 'success', submitted: 'info', uncertain: 'warning' } as const;
let open = false;
let current: AbortController | undefined;
const stateLabel = (on: boolean | null) => t(on === null ? 'operations.commandHistory.unknown' : on ? 'plants.measurements.on' : 'plants.measurements.off');

async function load(page = 1) {
 current?.abort();
 if (!open) return;
 const request = new AbortController();
 current = request;
 loading.value = true;
 failed.value = false;
 try {
  const result = await assetsApi.commands(props.assetId, page, pageSize.value, request.signal);
  if (!request.signal.aborted) history.value = result;
 } catch (cause) {
  if (request.signal.aborted) return;
  history.value = null;
  failed.value = true;
  if (cause instanceof ApiError && [401, 403].includes(cause.status)) emit('accessLost', cause);
 } finally {
  if (current === request) loading.value = false;
 }
}
function toggle(event: Event) {
 open = (event.currentTarget as HTMLDetailsElement).open;
 if (open) void load();
 else {
  current?.abort();
  history.value = null;
 }
}
watch(pageSize, () => load());
onDeviceCommand(id => { if (id === props.assetId) void load(); });
onScopeDispose(() => current?.abort());
</script>
<template>
 <details v-remember-disclosure="'commands'" class="command-history" @toggle.self="toggle">
  <DisclosureSummary icon="clock">{{ t('operations.commandHistory.title') }}</DisclosureSummary>
  <p v-if="failed" role="alert">{{ t('auth.errors.requestFailed') }}</p>
  <p v-else-if="loading && !history" role="status">{{ t('assets.loading') }}</p>
  <template v-else-if="history">
   <p v-if="!history.data.length">{{ t('operations.commandHistory.empty') }}</p>
   <ol v-else :aria-busy="loading">
    <li v-for="(command, index) in history.data" :key="index">
     <header>
      <strong>{{ t(`operations.commandHistory.origin.${command.origin}`) }}</strong>
      <time :datetime="command.createdAt">{{ formatDateTime(command.createdAt, locale) }}</time>
      <NTag size="small" :type="colors[command.status]">{{ t(command.status === 'submitted' ? 'operations.commandHistory.submitted' : `operations.schedules.results.${command.status}`) }}</NTag>
     </header>
     <dl>
      <div><dt>{{ t('operations.commandHistory.requested') }}</dt><dd>{{ stateLabel(command.requestedOn) }}</dd></div>
      <div><dt>{{ t('operations.commandHistory.observed') }}</dt><dd>{{ stateLabel(command.observedOn) }}</dd></div>
     </dl>
     <p>{{ t(`operations.commandHistory.diagnostic.${command.diagnostic}`) }}</p>
    </li>
   </ol>
   <CollectionPagination v-model:page-size="pageSize" :page="history.meta.current_page" :last-page="history.meta.last_page" :total="history.meta.total" :disabled="loading" @page="load" />
  </template>
 </details>
</template>
<style scoped>
.command-history { min-width: 0; color: var(--theme-text); font-size: .8rem; }
.command-history ol { margin: 0; padding: 0; list-style: none; }
.command-history li { display: grid; gap: var(--space-2); padding-block: var(--space-3); }
.command-history li + li { border-top: 1px solid var(--theme-border); }
.command-history header, .command-history dl > div { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-1) var(--space-2); }
.command-history time { margin-inline-end: auto; }
.command-history dl { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--space-2); margin: 0; }
.command-history dl > div { background: var(--theme-subtle); padding: var(--space-2); border-radius: .5rem; }
.command-history dd { margin: 0; font-weight: 600; }
.command-history dt, .command-history time, .command-history p { color: var(--theme-muted); font-size: .75rem; }
.command-history li p { margin: 0; line-height: 1.45; }
</style>
