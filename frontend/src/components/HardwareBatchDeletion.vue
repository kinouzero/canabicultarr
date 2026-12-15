<script setup lang="ts">
import { ref, shallowRef } from 'vue';
import { NAlert, NButton } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import { sensorsApi, type Sensor } from '../api/sensors';
import { assetsApi, type Asset } from '../api/assets';
import { ApiError } from '../api/auth';
import { useFeedback } from '../lib/feedback';
import AppIcon from './AppIcon.vue';
import ConfirmRecordDeletion from './ConfirmRecordDeletion.vue';

const props = defineProps<{ channels?: boolean; rows: (Asset | Sensor)[]; disabled: boolean }>();
const emit = defineEmits<{ deleted: [ids: string[]]; accessLost: [cause: ApiError] }>();
const { t, te } = useI18n();
const feedback = useFeedback();
const pending = shallowRef<(Asset | Sensor)[]>([]);
const busy = ref(false);
const error = ref('');

function open() {
 error.value = '';
 pending.value = [...props.rows];
}

function message(cause: unknown) {
 if (!(cause instanceof ApiError)) return t('auth.errors.requestFailed');
 if (cause.status === 403) return t('assets.errors.permission');
 for (const [index, row] of pending.value.entries()) {
  const code = cause.fields[`confirm_ids.${index}`]?.[0];
  if (code && te(code)) return `${row.name} · ${t(code)}`;
 }
 return t(te(cause.code) ? cause.code : 'auth.errors.requestFailed');
}

async function remove() {
 if (busy.value || !pending.value.length) return;
 busy.value = true;
 error.value = '';
 const ids = pending.value.map(row => row.id);
 try {
  await (props.channels ? sensorsApi : assetsApi).removeSelected(ids);
  pending.value = [];
  feedback.success(t(props.channels ? 'assets.channelsDeleted' : 'assets.batchDeleted', ids.length));
  emit('deleted', ids);
 } catch (cause) {
  if (cause instanceof ApiError && cause.status === 401) {
   pending.value = [];
   emit('accessLost', cause);
  } else error.value = message(cause);
 } finally {
  busy.value = false;
 }
}
</script>

<template>
 <NButton type="error" data-action-icon="trash" :disabled="disabled || !rows.length" @click="open">
  <template #icon><AppIcon name="trash" /></template>{{ t('actions.delete') }}
 </NButton>
 <ConfirmRecordDeletion v-if="pending.length" :name="t(channels ? 'assets.channelsCount' : 'assets.batchCount', pending.length)" :busy="busy"
  :message="t(channels ? 'assets.confirmChannelsDeletion' : 'assets.confirmBatchDeletion')" @cancel="pending = []" @confirm="remove">
  <NAlert v-if="error" type="error" role="alert">{{ error }}</NAlert>
  <ul class="deletion-list">
   <li v-for="row in pending" :key="row.id">
    <span>{{ row.name }} <small v-if="'assetTag' in row && row.assetTag">{{ row.assetTag }}</small></span>
    <small v-if="'device' in row">{{ row.device.name }} · {{ row.channelKey }}</small>
    <small v-else>{{ t('assets.channelCount', row.channelsCount) }}</small>
   </li>
  </ul>
 </ConfirmRecordDeletion>
</template>

<style scoped>
.deletion-list { display: grid; gap: var(--space-1); margin: var(--ui-content-gap) 0 0; padding: 0; list-style: none; }
.deletion-list li { display: flex; justify-content: space-between; align-items: center; gap: var(--space-2); padding: var(--space-2); border-radius: .5rem; background: var(--theme-subtle); overflow-wrap: anywhere; }
.deletion-list small { color: var(--theme-muted); }
.deletion-list li > small { flex-shrink: 0; }
</style>
