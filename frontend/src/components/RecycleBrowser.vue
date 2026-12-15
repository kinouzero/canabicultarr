<script setup lang="ts">
import { ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton } from 'naive-ui';
import { apiRequest, ApiError } from '../api/auth';
import { formatDateTime } from '../lib/date-time';
import { useActivityPage } from '../lib/activity-page';
import ActivityList from './ActivityList.vue';
import AppIcon from './AppIcon.vue';
import DetailDialog from './DetailDialog.vue';
import ListActionButton from './ListActionButton.vue';
const emit = defineEmits<{ restored: [] }>();
const { t, locale } = useI18n();
const open = ref(false);
const busy = ref('');
const error = ref('');
const feed = useActivityPage<{ id: string; kind: 'folder' | 'maintenance'; at: string; name: string }>(() => open.value ? 'recycle-bin' : null);
async function restore(id: string) {
 if (busy.value) return;
 busy.value = id; error.value = '';
 try {
  await apiRequest('recycle-bin/' + id + '/restore',{});
  emit('restored');
  const current = feed.result.value;
  await feed.load(current && current.data.length === 1 ? Math.max(1,current.current_page - 1) : current?.current_page);
 } catch (e) {
  const reason = e instanceof ApiError ? e.fields.record?.[0] : '';
  error.value = reason === 'recycle.parent' ? 'parent' : reason === 'recycle.conflict' ? 'conflict' : 'saveError';
 } finally { busy.value = ''; }
}
</script>
<template>
 <ListActionButton icon="archive" :label="t('followUp.recycle')" @click="error = ''; open = true" />
 <DetailDialog v-if="open" module icon="archive" :title="t('followUp.recycle')" :close-label="t('actions.close')" :busy="!!busy" @close="open = false">
  <p>{{ t('followUp.recoverable') }}</p>
  <p v-if="error" role="alert">{{ t('followUp.' + error) }}</p>
  <ActivityList :feed="feed" v-slot="{ row }">
   <AppIcon :name="row.kind === 'folder' ? 'folder' : 'scissors'" />
   <div class="activity-main"><strong>{{ row.name }}</strong><small>{{ t('followUp.' + row.kind) }} · {{ formatDateTime(row.at,locale) }}</small></div>
   <NButton size="small" :loading="busy === row.id" :disabled="!!busy" @click="restore(row.id)"><template #icon><AppIcon name="refresh" /></template>{{ t('followUp.restore') }}</NButton>
  </ActivityList>
 </DetailDialog>
</template>
