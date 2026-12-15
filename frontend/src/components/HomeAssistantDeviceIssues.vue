<script setup lang="ts">
import { ref, watch } from 'vue';
import { NButton as Button, NAlert as Alert } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import { ApiError } from '../api/auth';
import { measurementsApi, type HomeAssistantDeviceIssue } from '../api/measurements';
import en from '../locales/en/home-assistant-devices.json';
import fr from '../locales/fr/home-assistant-devices.json';
import AppIcon from './AppIcon.vue';
import DetailDialog from './DetailDialog.vue';
import Message from './AppMessage.vue';

const props = defineProps<{ assetIds: string[]; disabled: boolean }>();
const emit = defineEmits<{ removed: []; accessLost: [cause: ApiError] }>();
const { t } = useI18n({ useScope: 'local', messages: { en, fr } });
const issues = ref<HomeAssistantDeviceIssue[]>([]);
const selected = ref<HomeAssistantDeviceIssue | null>(null);
const removing = ref(false);
const notice = ref('');
const checkFailed = ref(false);
const refresh = ref(0);

function accessLost(error: unknown) {
 if (error instanceof ApiError && [401, 403].includes(error.status)) {
  emit('accessLost', error);
  return true;
 }
 return false;
}

watch([() => props.assetIds, refresh], async ([ids], _, onCleanup) => {
 const controller = new AbortController();
 onCleanup(() => controller.abort());
 issues.value = [];
 selected.value = null;
 checkFailed.value = false;
 if (!ids.length) return;
 try {
  const result = await measurementsApi.checkDevices(ids, controller.signal);
  if (controller.signal.aborted) return;
  if (!Array.isArray(result) || result.some(issue => !issue || !['missing', 'unavailable'].includes(issue.status))) {
   checkFailed.value = true;
   return;
  }
  issues.value = result;
 } catch (error) {
  if (!controller.signal.aborted && !accessLost(error)) checkFailed.value = true;
 }
}, { immediate: true });

async function remove() {
 const device = selected.value;
 if (!device?.revision || device.status !== 'missing' || removing.value || props.disabled) return;
 removing.value = true;
 try {
  await measurementsApi.removeDevice(device.assetId, device.revision);
  issues.value = issues.value.filter(issue => issue.assetId !== device.assetId);
  notice.value = 'removed';
  emit('removed');
 } catch (error) {
  if (!accessLost(error)) {
   notice.value = error instanceof ApiError && [404, 409].includes(error.status) ? 'changed' : 'failed';
   refresh.value++;
  }
 } finally {
  selected.value = null;
  removing.value = false;
 }
}
</script>

<template>
 <Message v-if="notice" :type="notice === 'removed' ? 'success' : 'error'">{{ t(notice) }}</Message>
 <Alert v-if="checkFailed" type="warning">{{ t('checkFailed') }}</Alert>
 <Alert v-for="issue in issues" :key="issue.assetId" :type="issue.status === 'missing' ? 'error' : 'warning'" :title="t(issue.status)">
  <div class="device-issue">
   <div><strong>{{ issue.name }}</strong> · {{ t('channels', issue.channels) }}
    <div v-if="issue.status === 'unavailable'">{{ t('offline') }}</div>
    <div v-else-if="!issue.revision">{{ t('blocked') }}</div>
   </div>
   <Button v-if="issue.status === 'missing' && issue.revision" type="error" secondary :aria-label="t('removeNamed', { name: issue.name })" :disabled="disabled || removing" @click="notice = ''; selected = issue">
    <template #icon><AppIcon name="trash" /></template>{{ t('remove') }}
   </Button>
  </div>
 </Alert>
 <DetailDialog v-if="selected" icon="trash" :title="t('removeNamed', { name: selected.name })" :close-label="$t('actions.close')" :busy="removing" @close="selected = null">
  <p>{{ t('confirm', { name: selected.name }) }} <strong>{{ t('channels', selected.channels) }}</strong></p>
  <p>{{ t('effects') }} <span v-if="selected.plants">{{ t('plants', selected.plants) }}</span></p>
  <div class="dialog-actions">
   <Button :disabled="removing" @click="selected = null">{{ $t('actions.cancel') }}</Button>
   <Button type="error" :loading="removing" :disabled="disabled || removing" @click="remove"><template #icon><AppIcon name="trash" /></template>{{ t('remove') }}</Button>
  </div>
 </DetailDialog>
</template>

<style scoped>
.device-issue { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: var(--ui-content-gap); overflow-wrap: anywhere; }
.device-issue > button { margin-inline-start: auto; }
</style>
