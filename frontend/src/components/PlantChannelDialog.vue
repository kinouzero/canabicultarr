<script setup lang="ts">
import { plantHeading } from '../lib/plant-title';
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton } from 'naive-ui';
import { ApiError } from '../api/auth';
import { plantsApi, type Plant } from '../api/plants';
import { useFeedback } from '../lib/feedback';
import { useUnsavedChanges } from '../lib/unsaved-changes';
import AppIcon from './AppIcon.vue';
import DiscardChangesDialog from './DiscardChangesDialog.vue';
import FormDialog from './FormDialog.vue';
import PlantChannelSelection from './PlantChannelSelection.vue';

const props = defineProps<{ plantId: string; name: string }>();
const emit = defineEmits<{ close: []; saved: []; accessLost: [cause: ApiError] }>();
const { t, te } = useI18n();
const feedback = useFeedback();
const plant = ref<Plant | null>(null);
const heading = computed(() => plantHeading(plant.value ?? { id: props.plantId, name: props.name }));
const selection = ref<string[] | null>(null);
const devicesWithChannels = computed(() => {
 const ids = new Set(plant.value?.measurements.map(reading => reading.device.id));
 return plant.value?.devices.filter(device => ids.has(device.id)) ?? [];
});
const saving = ref(false);
const error = ref('');
const dirty = computed(() => !!plant.value && JSON.stringify(selection.value) !== JSON.stringify(plant.value.summarySensorIds ?? null));
const unsaved = useUnsavedChanges(dirty, saving);
let active = true;
onUnmounted(() => { active = false; });

async function close() {
 if (await unsaved.confirmDiscard()) emit('close');
}

function failure(cause: unknown) {
 if (cause instanceof ApiError && [401, 403].includes(cause.status)) {
  emit('accessLost', cause);
  return;
 }
 const code = cause instanceof ApiError ? cause.code : '';
 error.value = /^(plants|auth)\.errors\.[A-Za-z]+$/.test(code) && te(code) ? code : 'auth.errors.requestFailed';
}

onMounted(async () => {
 try {
  const result = await plantsApi.get(props.plantId);
  if (!active) return;
  if (!result.canManage) { error.value = 'auth.errors.forbidden'; return; }
  selection.value = result.summarySensorIds ?? null;
  plant.value = result;
 } catch (cause) {
  if (active) failure(cause);
 }
});

async function save() {
 if (!plant.value || saving.value || !dirty.value) return;
 saving.value = true;
 error.value = '';
 try {
  await plantsApi.update(plant.value.id, { version: plant.value.version, summary_sensor_ids: selection.value });
  if (!active) return;
  feedback.success(t('plants.updated'));
  emit('saved');
 } catch (cause) {
  if (active) failure(cause);
 } finally {
  saving.value = false;
 }
}
</script>

<template>
 <DiscardChangesDialog v-if="unsaved.pending.value" @decision="unsaved.finish" />
 <FormDialog size="compact" icon="sensor" :visible="true" :title="t('plants.measurements.configure', { name: heading.title })" :reference="heading.reference"
  :close-label="t('actions.close')" :busy="saving" :error="error ? t(error) : ''" @update:visible="!$event && close()">
  <PlantChannelSelection v-if="plant?.measurements.length" v-model="selection" :devices="devicesWithChannels" :readings="plant.measurements" :disabled="saving" />
  <p v-else-if="!error" role="status">{{ t(plant ? 'plants.measurements.noChannels' : 'plants.loading') }}</p>
  <template #footer>
   <NButton :disabled="saving" @click="close"><template #icon><AppIcon name="close" /></template>{{ t('actions.cancel') }}</NButton>
   <NButton type="primary" :disabled="!dirty" :loading="saving" @click="save"><template #icon><AppIcon name="check" /></template>{{ t('actions.save') }}</NButton>
  </template>
 </FormDialog>
</template>
