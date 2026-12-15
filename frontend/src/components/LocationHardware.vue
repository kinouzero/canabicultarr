<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { NButton } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import { ApiError } from '../api/auth';
import { locationsApi, type DeviceChange, type LocationNode } from '../api/locations';
import type { Plant } from '../api/plants';
import AppIcon from './AppIcon.vue';
import HardwareAssignments from './HardwareAssignments.vue';

const props = defineProps<{ location: LocationNode | null; readonly?: boolean; disabled?: boolean }>();
const emit = defineEmits<{ accessLost: [cause: ApiError] }>();
const changes = defineModel<DeviceChange[]>({ default: () => [] });
const { t } = useI18n();
const original = new Set<string>();
const devices = ref<Plant['devices']>([]);
const remaining = ref(0);
const loading = ref(false);
const failed = ref(false);
const total = computed(() => devices.value.length + remaining.value);
let page = 1;
let active = true;

async function load() {
 if (!props.location || loading.value) return;
 loading.value = true;
 failed.value = false;
 try {
  const result = await locationsApi.devices(props.location, page);
  if (!active) return;
  for (const row of result.data) {
   if (original.has(row.id)) continue;
   original.add(row.id);
   devices.value.push(row);
  }
  remaining.value = page < result.meta.last_page ? Math.max(0, result.meta.total - original.size) : 0;
  page++;
 } catch (cause) {
  if (!active) return;
  failed.value = true;
  if (cause instanceof ApiError && [401, 403].includes(cause.status)) emit('accessLost', cause);
 } finally {
  loading.value = false;
 }
}

function update(rows: Plant['devices']) {
 const ids = new Set(rows.map(row => row.id));
 changes.value = [
  ...rows.filter(row => !original.has(row.id)).map(row => ({ id: row.id, attached: true })),
  ...[...original].filter(id => !ids.has(id)).map(id => ({ id, attached: false })),
 ];
 devices.value = rows;
}

onMounted(load);
onUnmounted(() => { active = false; });
</script>

<template>
 <p v-if="loading && !devices.length" role="status">{{ t('assets.loading') }}</p>
 <HardwareAssignments v-else picker-id="location-device-picker" :model-value="devices" :total="total" :readonly="readonly"
  :disabled="disabled || loading || failed || changes.length >= 100" :unavailable="asset => !original.has(asset.id) && asset.locations.some(place => place.id === location?.id && place.type === location.kind)"
  @update:model-value="update" @access-lost="emit('accessLost', $event)">
  <template #footer>
   <span v-if="changes.length >= 100" role="status">{{ t('assets.changeLimit') }}</span>
   <span v-if="failed" role="alert">{{ t('auth.errors.requestFailed') }}</span>
   <NButton v-if="failed || remaining" attr-type="button" :loading="loading" :disabled="disabled" @click="load">
    <template #icon><AppIcon :name="failed ? 'refresh' : 'plus'" /></template>
    {{ t(failed ? 'actions.refresh' : 'selectControl.more') }}
   </NButton>
  </template>
 </HardwareAssignments>
</template>
