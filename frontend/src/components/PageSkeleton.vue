<script setup lang="ts">
import { useI18n } from 'vue-i18n';
import { NButton } from 'naive-ui';
import AppIcon from './AppIcon.vue';
defineOptions({ inheritAttrs: false });
defineProps<{ compact?: boolean; error?: Error }>();
function retry() { window.location.reload(); }
const { t } = useI18n();
</script>

<template>
  <div v-if="error" class="page-unavailable" role="alert">
    <span>{{ t('quickAccess.loadError') }}</span>
    <NButton @click="retry"><template #icon><AppIcon name="refresh" /></template>{{ t('auth.retry') }}</NButton>
  </div>
  <div v-else class="page-placeholder" :class="{ compact }" role="status" :aria-label="t('quickAccess.loading')" aria-busy="true">
    <span v-for="i in compact ? 1 : 3" :key="i" aria-hidden="true" />
  </div>
</template>

<style scoped>
.page-unavailable { display: flex; flex-wrap: wrap; align-items: center; gap: var(--ui-content-gap); padding: var(--space-3); }
.page-placeholder { display: grid; gap: var(--ui-content-gap); }
.page-placeholder span { border-radius: .75rem; background: color-mix(in srgb, var(--theme-muted) 13%, transparent); height: 5rem; }
.page-placeholder span:first-child { width: 40%; height: 1.6rem; }
.page-placeholder.compact span { width: 100%; height: .6rem; }
@media (prefers-reduced-motion: no-preference) {
  .page-placeholder { animation: loading 1s ease-in-out infinite alternate; }
  @keyframes loading { to { opacity: .48; } }
}
</style>
