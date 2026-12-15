<script setup lang="ts">
import { useI18n } from 'vue-i18n';
import { NTag } from 'naive-ui';
import { assetsApi, type Asset } from '../api/assets';
import type { ApiError } from '../api/auth';
import type { Plant } from '../api/plants';
import type { ReferenceOption } from '../api/sensors';
import { locationLabel } from '../lib/location';
import AppIcon from './AppIcon.vue';
import ListActionButton from './ListActionButton.vue';
import PlantHardwareIdentity from './PlantHardwareIdentity.vue';
import ReferenceSelect from './ReferenceSelect.vue';

type Device = Plant['devices'][number];
const props = defineProps<{
 pickerId?: string;
 disabled?: boolean;
 readonly?: boolean;
 limit?: number;
 total?: number;
 unavailable?: (asset: Asset) => boolean;
}>();
const devices = defineModel<Device[]>({ required: true });
const emit = defineEmits<{ accessLost: [cause: ApiError] }>();
const { t } = useI18n();

async function fetchDevices(query: string, page: number) {
 const result = await assetsApi.list(query, '', '', page);
 return {
  ...result,
  data: result.data.map(row => ({
   id: row.id, name: row.name, category: row.category, status: row.status,
   detail: [t(`assets.categories.${row.category}`), row.assetTag, ...row.locations.map(value => locationLabel(value))].filter(Boolean).join(' · '),
   disabled: row.status === 'retired' || props.unavailable?.(row),
  })),
 };
}

function add(row: (ReferenceOption & Partial<Device>) | null) {
 if (!row?.status || devices.value.some(device => device.id === row.id)) return;
 devices.value = [...devices.value, { id: row.id, name: row.name, category: row.category, status: row.status }];
}
</script>

<template>
 <fieldset class="hardware-assignments dialog-section">
  <legend><AppIcon name="device" />{{ t('assets.devices') }}<NTag round size="small">{{ total ?? devices.length }}</NTag></legend>
  <slot />
  <ReferenceSelect v-if="!readonly" :id="pickerId" :label="t('assets.addDevice')" :fetch-page="fetchDevices"
   :disabled="disabled || (limit != null && devices.length >= limit)" :exclude-ids="devices.map(row => row.id)"
   @option="add" @access-lost="emit('accessLost', $event)" />
  <ul v-if="devices.length" class="plant-hardware-list">
   <li v-for="device in devices" :key="device.id" class="plant-hardware-row">
    <PlantHardwareIdentity :device="device" />
    <ListActionButton v-if="!readonly" icon="unlink" :label="t('assets.removeDevice', { name: device.name })"
     :disabled="disabled" @click="devices = devices.filter(row => row.id !== device.id)" />
   </li>
  </ul>
  <p v-else-if="!total" class="hardware-empty">{{ t('assets.noDevices') }}</p>
  <slot name="footer" />
 </fieldset>
</template>

<style scoped>
.hardware-assignments { display: grid; min-width: 0; gap: var(--ui-content-gap); padding: 0; margin: 0; border: 0; }
.hardware-assignments legend { display: flex; align-items: center; gap: var(--space-2); padding: 0; margin-bottom: var(--ui-content-gap); font-weight: 600; }
.hardware-assignments .reference-select, .hardware-assignments .plant-hardware-list { margin: 0; }
.hardware-assignments .plant-hardware-list { grid-template-columns: repeat(auto-fit, minmax(min(100%, 17rem), 1fr)); }
.hardware-assignments .plant-hardware-row { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; }
.hardware-empty { margin: 0; padding: var(--space-3); background: var(--theme-subtle); border-radius: .75rem; color: var(--theme-muted); font-size: .82rem; text-align: center; }
</style>
