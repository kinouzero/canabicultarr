<script setup lang="ts">
import { refreshDeviceReadings } from '../lib/device-readings';
import { computed, onUnmounted, ref, watch } from 'vue';
import { NButton, NTag } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import { ApiError } from '../api/auth';
import type { PlantMeasurement } from '../api/plants';
import { sensorsApi } from '../api/sensors';
import AppIcon from './AppIcon.vue';
import { assetCategoryIcon } from '../lib/asset-category';
import Message from './AppMessage.vue';
import PumpControl from './PumpControl.vue';
const props = defineProps<{ reading: PlantMeasurement }>();
const emit = defineEmits<{ accessLost: [cause: ApiError] }>();
const { t, te } = useI18n();
const pump = ref<InstanceType<typeof PumpControl> | null>(null);
const busy = ref(false); const error = ref(''); const success = ref(false);
const live = ref<boolean | null>(null);
let pending: { id: string; on: boolean } | null = null;
let active = true;
onUnmounted(() => { active = false; });
watch([() => props.reading.value, () => props.reading.observedAt, () => props.reading.sourceRevision], () => { live.value = null; });
watch(() => props.reading.sourceRevision, () => { pending = null; });
const on = computed(() => live.value ?? (props.reading.value === null ? null : Number(props.reading.value) === 1));
const label = computed(() => t(on.value === null ? 'assets.power.unknown' : on.value ? 'plants.measurements.on' : 'plants.measurements.off'));
const isPump = computed(() => props.reading.switchControl?.kind === 'pump');
const action = computed(() => t(isPump.value ? 'plants.measurements.control' : on.value ? 'assets.power.turnOff' : 'assets.power.turnOn'));
const actionLabel = computed(() => `${action.value} · ${props.reading.sensorName}`);
async function toggle() {
 if (busy.value || !props.reading.switchControl?.canControl) return;
 busy.value = true; error.value = ''; success.value = false;
 const { sensorId, sourceRevision, device } = props.reading;
 const currentSource = () => active && props.reading.sensorId === sensorId && props.reading.sourceRevision === sourceRevision;
 try {
  const desired = on.value !== true;
  if (pending?.on !== desired) pending = { id: crypto.randomUUID(), on: desired };
  const result = await sensorsApi.switchPower(sensorId, pending.on, pending.id);
  pending = null;
  refreshDeviceReadings(device.id);
  if (currentSource()) { live.value = result.isOn; success.value = true; }
 } catch (cause) {
  if (!currentSource()) return;
  if (cause instanceof ApiError) {
   pending = null;
   if (cause.status >= 500) refreshDeviceReadings(device.id);
  }
  const code = cause instanceof ApiError ? cause.code : '';
  error.value = code && te(code) ? code : 'auth.errors.requestFailed';
  if (cause instanceof ApiError && [401, 403].includes(cause.status)) emit('accessLost', cause);
 } finally { busy.value = false; }
}
function activate() {
 if (!props.reading.switchControl?.canControl) return;
 if (isPump.value) void pump.value?.open();
 else void toggle();
}
</script>
<template>
 <span class="channel-switch">
  <span class="reading-value" role="status">
   <span v-if="on === null" class="switch-unknown">{{ label }}</span>
   <NTag v-else :type="on ? 'success' : 'default'">{{ label }}</NTag>
  </span>
  <NButton v-if="reading.switchControl?.canControl" size="small" class="switch-command" :aria-disabled="busy"
   :loading="busy" :aria-label="actionLabel" :title="actionLabel" @click.stop="activate">
   <template #icon><AppIcon :name="isPump ? 'pump' : assetCategoryIcon(reading.device.category)" /></template>
   {{ action }}
  </NButton>
 </span>
 <PumpControl v-if="isPump && reading.switchControl?.canControl" ref="pump" hide-trigger
  :asset-id="reading.device.id" :name="reading.device.name" @access-lost="emit('accessLost', $event)" />
 <Message v-if="error" type="error" closable>{{ t(error) }}</Message>
 <Message v-if="success" type="success" closable>{{ t('assets.power.sent') }}</Message>
</template>
<style scoped>
.channel-switch { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-1-5); min-width: 0; }
.reading-value { display: inline-flex; min-width: 0; }
.switch-unknown { color: var(--theme-muted); font-size: .7rem; line-height: 1.35; white-space: normal; overflow-wrap: anywhere; }
:is(#workspace-content, .app-dialog) .channel-switch .switch-command {
 flex: 1 0 6.75rem; max-width: min(100%, 10rem); min-height: 2rem;
 padding: 0 var(--space-1-5); gap: var(--space-1); font-size: .75rem;
}
.switch-command :deep(.n-button__icon) { margin: 0; }
.switch-command :deep(.n-button__content) { white-space: nowrap; }
.switch-command svg { width: .9rem; height: .9rem; }
.switch-command:focus-visible { outline: 2px solid var(--theme-focus); outline-offset: 2px; }
</style>
