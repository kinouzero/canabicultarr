<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { ApiError } from '../api/auth';
import { instanceSettingsApi, type InstanceStatus } from '../api/instanceSettings';
import { formatDateTime } from '../lib/date-time';
import { useRememberDisclosure } from '../lib/disclosure-preferences';
import { registerModuleMessages } from '../lib/locale-messages';
import en from '../locales/en/instance-health.json';
import fr from '../locales/fr/instance-health.json';
import AppIcon from './AppIcon.vue';
import BackupGuide from './BackupGuide.vue';
import DisclosureSummary from './DisclosureSummary.vue';
import PageSkeleton from './PageSkeleton.vue';

const emit = defineEmits<{ accessLost: [cause: ApiError] }>();
const { t, locale, mergeLocaleMessage } = useI18n({ useScope: 'global' });
registerModuleMessages(mergeLocaleMessage, { en: { health: en }, fr: { health: fr } });
const vRememberDisclosure = useRememberDisclosure('InstanceHealth');
const controller = new AbortController();
const loading = ref(false);
const status = ref<InstanceStatus>();
const backup = computed(() => status.value?.backups);
const storage = computed(() => {
 const disk = status.value?.storage;
 if (disk?.driver === 's3') return 'S3';
 if (disk?.freeBytes == null) return t('health.local');
 const count = (disk.freeBytes / 1024 ** 3).toLocaleString(locale.value, { maximumFractionDigits: 2 });
 return t('health.free', { count });
});
const integrations = { homeAssistant: 'Home Assistant', homebridge: 'Homebridge', mqtt: 'MQTT', oidc: 'OIDC' };

async function reload() {
 if (loading.value) return;
 loading.value = true;
 try {
  const result = await instanceSettingsApi.status(controller.signal);
  if (!controller.signal.aborted) status.value = result;
 } catch (cause) {
  status.value = undefined;
  if (!controller.signal.aborted && cause instanceof ApiError && [401, 403].includes(cause.status)) emit('accessLost', cause);
 } finally {
  loading.value = false;
 }
}
defineExpose({ loading, reload });
onMounted(reload);
onUnmounted(() => controller.abort());
</script>

<template>
 <section class="health" :aria-label="t('health.title')">
  <h2><AppIcon name="diagnostics" />{{ t('health.title') }}</h2>
  <PageSkeleton v-if="loading && !status" />
  <p v-else-if="!status" role="status">{{ t('health.error') }}</p>
  <template v-else>
   <div class="health-summary">
    <article>
     <h3><AppIcon name="database" />{{ t('health.data') }}</h3>
     <dl>
      <div><dt>{{ t('health.database') }}</dt><dd>{{ status.database === 'pgsql' ? 'PostgreSQL' : status.database === 'sqlite' ? 'SQLite' : status.database }}</dd></div>
      <div><dt>{{ t('health.files') }}</dt><dd>{{ storage }}</dd></div>
      <div><dt>{{ t('health.queue') }}</dt><dd>{{ status.queue.synchronous ? t('health.sync') : status.queue.size ?? t('health.unknown') }}</dd></div>
      <div><dt>{{ t('health.failed') }}</dt><dd><AppIcon v-if="status.queue.failed" name="warning" />{{ status.queue.failed ?? t('health.unknown') }}</dd></div>
     </dl>
    </article>
    <article>
     <h3><AppIcon name="plug" />{{ t('health.connections') }}</h3>
     <dl>
      <div v-for="(label, name) in integrations" :key="name">
       <dt>{{ label }}</dt><dd><AppIcon v-if="status.configured[name]" name="check" />{{ t(status.configured[name] ? 'health.configured' : 'health.off') }}</dd>
      </div>
     </dl>
     <small>{{ t('health.probe') }}</small>
    </article>
    <article>
     <h3><AppIcon name="archive" />{{ t('health.backups') }}</h3>
     <p v-if="status.desktop">{{ t('health.desktop') }}</p>
     <template v-else-if="backup">
      <dl>
       <div><dt>{{ t('health.schedule') }}</dt><dd>{{ t('health.' + (backup.enabled ? backup.frequency ?? 'invalid' : 'disabled')) }}</dd></div>
       <div><dt>{{ t('health.archives') }}</dt><dd>{{ backup.archives?.count ?? t('health.unknown') }}</dd></div>
       <div v-if="backup.archives?.latestAt"><dt>{{ t('health.latest') }}</dt><dd>{{ formatDateTime(backup.archives.latestAt, locale) }}</dd></div>
      </dl>
      <template v-if="backup.integrity">
       <div class="fingerprints"><strong>{{ t('followUp.verify') }}</strong>
       <small v-if="backup.integrity.at">{{ formatDateTime(backup.integrity.at, locale) }}</small>
       <small>{{ t('followUp.checked', { n: backup.integrity.verified }) }}</small>
       <small v-if="backup.integrity.failed" role="alert"><AppIcon name="warning" />{{ t('followUp.failedChecks', { n: backup.integrity.failed }) }}</small>
       <small v-if="backup.archives?.unchecked">{{ t('followUp.unchecked', { n: backup.archives.unchecked }) }}</small>
       <small>{{ t('followUp.hashOnly') }}</small></div>
      </template>
      <small v-if="backup.enabled && !backup.recipient"><AppIcon name="warning" />{{ t('health.keyMissing') }}</small>
     </template>
     <BackupGuide :desktop="status.desktop" />
    </article>
   </div>
   <details v-remember-disclosure="'changes'">
    <DisclosureSummary icon="journal">{{ t('health.history') }}</DisclosureSummary>
    <p v-if="!status.changes.length">{{ t('health.empty') }}</p>
    <ul v-else>
     <li v-for="change in status.changes" :key="change.group + change.version + change.changedAt">
      <strong>{{ t('health.groups.' + change.group) }}</strong>
      <span>{{ change.actor ?? t('health.unknown') }}</span>
      <time :datetime="change.changedAt">{{ formatDateTime(change.changedAt, locale) }}</time>
     </li>
    </ul>
   </details>
  </template>
 </section>
</template>

<style scoped>
.fingerprints { display: grid; gap: var(--space-1); margin: var(--space-2) 0; }
.fingerprints [role=alert] { display: flex; align-items: center; gap: var(--space-1); color: var(--theme-danger); }
.health, article, dl { display: grid; min-width: 0; gap: var(--space-2); }
.health { gap: var(--ui-content-gap); margin-bottom: var(--ui-content-gap); }
.health-summary { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 16rem), 1fr)); gap: var(--ui-content-gap); }
article { align-content: start; border: 1px solid var(--theme-border); border-radius: .85rem; background: var(--theme-surface); padding: var(--space-3); font-size: .84rem; }
h2, h3, dd, small { display: flex; align-items: center; gap: var(--ui-icon-gap); }
svg { flex: none; width: 1em; height: 1em; }
h2, h3, dl, p, dd, ul { margin: 0; }
h2 { font-size: 1rem; }
h3 { font-size: .92rem; }
dt, small, time, p { color: var(--theme-muted); }
dl > div { display: flex; flex-wrap: wrap; justify-content: space-between; gap: var(--space-1); }
dd { font-weight: 600; }
article :deep(button) { justify-self: start; }
ul { padding: 0; }
li { display: flex; flex-wrap: wrap; gap: var(--space-2); padding: var(--space-2); overflow-wrap: anywhere; font-size: .85rem; }
li + li { border-top: 1px solid var(--theme-border); }
time { margin-left: auto; }
details p { padding: var(--space-2); }
</style>
