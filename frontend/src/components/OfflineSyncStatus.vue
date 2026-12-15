<script setup lang="ts">
import { useI18n } from 'vue-i18n';
import { useOfflineSync } from '../lib/offline-sync';
import { formatDateTime } from '../lib/date-time';
import AppIcon from './AppIcon.vue';

defineProps<{ disabled: boolean }>();
defineEmits<{ open: [] }>();
const { t, locale } = useI18n();
const { pending, conflicts, lastSyncAt, status } = useOfflineSync();
const icons = {
  online: 'check', synced: 'check', waiting: 'clock', running: 'refresh',
  conflicts: 'warning', failed: 'warning', offline: 'warning', unavailable: 'warning',
};
</script>

<template>
  <button type="button" class="sync-summary" :data-state="status" :disabled="disabled"
    :title="t('offlineSync.open')" @click="$emit('open')">
    <span id="navigation-sync" aria-live="polite" aria-atomic="true">
      <strong><AppIcon :name="icons[status]" />{{ t(`offlineSync.${status}`) }}</strong>
      <span>{{ t('offlineSync.pending', { count: pending }) }} · {{ t('offlineSync.conflictCount', conflicts) }}</span>
      <span v-if="lastSyncAt">
        {{ t('offlineSync.last') }} <time :datetime="lastSyncAt">{{ formatDateTime(lastSyncAt, locale) }}</time>
      </span>
      <span v-else>{{ t('offlineSync.none') }}</span>
    </span>
    <AppIcon name="chevron" />
  </button>
</template>

<style scoped>
.sync-summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex: none;
  gap: var(--space-1);
  margin: var(--space-2) var(--space-3);
  padding: var(--space-2) var(--space-3);
  border: 0;
  border-radius: .65rem;
  background: var(--theme-subtle);
  color: var(--theme-muted);
  font: inherit;
  font-size: .73rem;
  text-align: left;
  cursor: pointer;
}
.sync-summary:hover { color: var(--theme-text); }
.sync-summary:focus-visible { outline: 2px solid var(--theme-focus); }
.sync-summary > span { display: grid; gap: var(--space-1); min-width: 0; overflow-wrap: anywhere; }
.sync-summary strong { display: flex; align-items: center; gap: var(--space-1-5); font-size: .81rem; color: var(--theme-text); }
.sync-summary svg { flex: none; width: 1rem; height: 1rem; }
.sync-summary > svg { transform: rotate(-90deg); }
.sync-summary strong svg { color: var(--theme-success); }
.sync-summary:is([data-state="offline"], [data-state="waiting"]) strong svg { color: var(--theme-warning); }
.sync-summary:is([data-state="conflicts"], [data-state="failed"], [data-state="unavailable"]) strong svg { color: var(--theme-danger); }
.sync-summary time { font-variant-numeric: tabular-nums; }
</style>
