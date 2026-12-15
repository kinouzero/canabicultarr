<script setup lang="ts">
import { computed, onScopeDispose, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton } from 'naive-ui';
import { apiRequest } from '../api/auth';
import AppIcon from './AppIcon.vue';
import DisclosureSummary from './DisclosureSummary.vue';
import { useRememberDisclosure } from '../lib/disclosure-preferences';
const vRememberDisclosure = useRememberDisclosure('SiteArchive');
const props = defineProps<{ site: string }>();
const { t } = useI18n();
const path = 'sites/' + props.site + '/exports';
const current = ref<{ id: string; status: string } | null>(null);
const pending = computed(() => ['queued','processing'].includes(current.value?.status ?? ''));
const loading = ref(false);
const failed = ref(false);
const expanded = ref(false);
let timer: ReturnType<typeof setTimeout>;
let polls = 0;
const controller = new AbortController();
async function refresh(create = false) {
 if (loading.value || !expanded.value) return;
 clearTimeout(timer);
 loading.value = true; failed.value = false;
 try {
  if (create) {
   const job = await apiRequest<{ id: string }>(path,{});
   current.value = { id: job.id, status: 'queued' };
  } else {
   const result = await apiRequest<{ current: typeof current.value }>(path,undefined,{signal:controller.signal});
   current.value = result.current;
  }
  if (pending.value && ++polls <= 40 && expanded.value && !controller.signal.aborted) timer = setTimeout(() => refresh(),3000);
 } catch { failed.value = true; }
 finally { loading.value = false; }
}
function toggle(event: Event) {
 expanded.value = (event.target as HTMLDetailsElement).open;
 clearTimeout(timer); polls = 0;
 if (expanded.value) void refresh();
}
onScopeDispose(() => { controller.abort(); clearTimeout(timer); });
</script>
<template>
 <details v-remember-disclosure="site + ':exports'" @toggle="toggle">
  <DisclosureSummary icon="download">{{ t('followUp.archive') }}</DisclosureSummary>
  <div class="archive-panel">
   <small>{{ t('followUp.archiveInfo') }}</small>
   <p role="alert" v-if="failed || current?.status === 'failed'">{{ t('followUp.failed') }}</p>
   <span role="status" v-else-if="pending">{{ t('followUp.pending') }}</span>
   <NButton v-if="failed || (pending && polls > 40)" size="small" @click="polls = 0; refresh()">{{ t('followUp.retry') }}</NButton>
   <NButton v-if="!pending && !failed" size="small" :disabled="loading" @click="polls = 0; refresh(true)">
    <template #icon><AppIcon name="archive" /></template>{{ t('followUp.prepare') }}
   </NButton>
   <NButton v-if="!failed && current?.status === 'ready'" tag="a" :href="'/api/v1/' + path + '/' + current.id" size="small" type="primary">
    <template #icon><AppIcon name="download" /></template>{{ t('followUp.download') }}
   </NButton>
  </div>
 </details>
</template>
<style scoped>
.archive-panel { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-2); padding: var(--space-3) 0; }
.archive-panel small { flex-basis: 100%; }
</style>
