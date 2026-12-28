<script setup lang="ts">
import { plantHeading, plantOption } from '../lib/plant-title';
import { refreshDeviceReadings } from '../lib/device-readings';
import { computed, onUnmounted, ref, useId, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton as Button } from 'naive-ui';
import Message from './AppMessage.vue';
import AppIcon from './AppIcon.vue';
import ListActionButton from './ListActionButton.vue';
import FormDialog from './FormDialog.vue';
import ReferenceSelect from './ReferenceSelect.vue';
import type { Page } from '../api/types';
import type { ReferenceOption } from '../api/sensors';
import PlantWateringDialog from './PlantWateringDialog.vue';
import { assetsApi, type PumpContext, type PumpActivation } from '../api/assets';
import { ApiError } from '../api/auth';
const props = defineProps<{ assetId: string; name: string; plantId?: string; disabled?: boolean; labeled?: boolean; hideTrigger?: boolean }>();
const emit = defineEmits<{ saved: []; accessLost: [cause: ApiError] }>();
const { t, te } = useI18n(); const id = useId();
const sent = ref<'started' | 'stopped' | null>(null);
const pending = ref<'start' | 'stop' | null>(null);
const busy = computed(() => pending.value !== null);
const opened = ref(false); const loading = ref(false); const error = ref(''); const context = ref<PumpContext | null>(null); const selected = ref(''); const activation = ref<PumpActivation | null>(null); const watering = ref(false); let requestId = ''; let active = true;
const manyPlants = ref(false);
const plant = computed(() => context.value?.plants.find(row => row.id === selected.value));
const stoppable = computed(() => context.value?.stoppable ?? null);
const running = computed(() => context.value?.running && !context.value.running.stoppedAt ? context.value.running : null);
const canRunWithoutPlant = computed(() => !props.plantId && !!context.value?.canRunWithoutPlant);
const plantPlaceholder = computed(() => t(canRunWithoutPlant.value ? 'assets.pump.withoutWatering' : 'assets.pump.choosePlant'));
const canStart = computed(() => !running.value && (!!plant.value || (canRunWithoutPlant.value && !selected.value)));
const canStop = computed(() => !!stoppable.value || !!context.value?.canStopDirectly);
function failure(cause: unknown) { const code = cause instanceof ApiError ? cause.code : ''; error.value = te(code) ? code : 'auth.errors.requestFailed'; if (cause instanceof ApiError && [401, 403].includes(cause.status)) emit('accessLost', cause); }
async function load(initial = false) {
 loading.value = true;
 try {
  const plantId = props.plantId ?? (manyPlants.value ? selected.value : '');
  const data = await assetsApi.pumpContext(props.assetId, plantId ? { plant_id: plantId } : {});
  if (!active) return;
  context.value = data;
  manyPlants.value ||= data.plantsMeta.last_page > 1;
  if (initial && (data.directlyAssigned || !canRunWithoutPlant.value) && !manyPlants.value && !selected.value && data.plants.length === 1) selected.value = data.plants[0]!.id;
 } catch (cause) { if (active) failure(cause); }
 finally { loading.value = false; }
}
async function open() {
 opened.value = true; sent.value = null; error.value = ''; activation.value = null;
 context.value = null; selected.value = props.plantId ?? ''; manyPlants.value = false;
 requestId = crypto.randomUUID();
 await load(true);
}
async function command(action: 'start' | 'stop') {
 if (busy.value || loading.value || !(action === 'start' ? canStart.value : canStop.value)) return;
 pending.value = action; error.value = ''; sent.value = null;
 try {
  if (action === 'start') {
   await assetsApi.activatePump(props.assetId, plant.value?.id ?? null, requestId);
   requestId = crypto.randomUUID();
  } else if (stoppable.value) {
   await assetsApi.stopPump(props.assetId, stoppable.value.id);
  } else {
   await assetsApi.stopPumpDirectly(props.assetId);
  }
  refreshDeviceReadings(props.assetId);
  if (active) {
   sent.value = action === 'start' ? 'started' : 'stopped';
   await load();
  }
 } catch (cause) {
  if (cause instanceof ApiError && cause.status >= 500) refreshDeviceReadings(props.assetId);
  if (active) {
   if (action === 'start') await load();
   failure(cause);
  }
 } finally { pending.value = null; }
}
function record() { if (plant.value?.activation) { activation.value = plant.value.activation; watering.value = true; } }
function close() { if (!busy.value) opened.value = false; }
async function saved() { watering.value = false; emit('saved'); await load(); }
async function plantOptions(search: string, page: number): Promise<Page<ReferenceOption>> {
 const data = await assetsApi.pumpContext(props.assetId, { search, page: String(page) });
 return { data: data.plants.map(plantOption), meta: data.plantsMeta };
}
async function status() {
 if (!context.value || busy.value || loading.value || document.hidden) return;
 loading.value = true;
 try {
  const data = await assetsApi.pumpStatus(props.assetId);
  if (active && context.value) {
   const stopped = context.value.running && !data.running;
   Object.assign(context.value, data);
   if (stopped) refreshDeviceReadings(props.assetId);
  }
 } catch (cause) { if (active) failure(cause); }
 finally { loading.value = false; }
}
let poll: ReturnType<typeof setInterval> | undefined;
watch(() => opened.value && !!running.value, enabled => {
 if (poll) clearInterval(poll);
 poll = enabled ? setInterval(() => void status(), 3000) : undefined;
});
onUnmounted(() => { active = false; if (poll) clearInterval(poll); });
defineExpose({ open });
</script>
<template>
 <Button v-if="labeled && !hideTrigger" :aria-label="t('assets.pump.open', { name })" type="default" data-action-icon="pump" :disabled="disabled" @click.stop="open"><template #icon><AppIcon name="pump" /></template><span>{{ t('assets.categories.pump') }}</span></Button>
 <ListActionButton v-else-if="!hideTrigger" icon="pump" :label="t('assets.pump.open', { name })" :disabled="disabled" @click.stop="open" />
 <Message v-if="sent" type="success" closable>{{ t(sent === 'started' ? 'assets.pump.started' : 'assets.pump.stopped', { name }) }}</Message>
 <FormDialog v-if="opened && !watering" :visible="true" size="compact" icon="pump" :title="name" :close-label="t('actions.close')" :busy="busy" :error="error ? t(error) : ''" @update:visible="!$event && close()"><p v-if="loading" role="status">{{ t('assets.loading') }}</p>
  <template v-if="context"><p v-if="context.mode">{{ t(`assets.pump.modes.${context.mode}`) }}<span v-if="context.mode === 'timer'"> · {{ context.seconds }} s</span> · {{ t(`assets.pump.help.${context.mode}`) }}</p>
   <Message v-if="running || stoppable?.stopStatus === 'failed'" :type="stoppable?.stopStatus === 'failed' ? 'error' : 'info'" closable>{{ t(stoppable?.stopStatus === 'failed' ? 'assets.pump.stopFailed' : 'assets.pump.running') }}</Message>
   <ReferenceSelect v-if="manyPlants && !plantId" v-model="selected" :label="t('assets.pump.plant')" :placeholder="plantPlaceholder" :selected="plant ? plantOption(plant) : null" :fetch-page="plantOptions" :disabled="busy || loading" @select="load()" @access-lost="emit('accessLost', $event)" />
   <p v-else-if="!context.plants.length">{{ t(canRunWithoutPlant ? 'assets.pump.standaloneHelp' : 'assets.pump.noPlants') }}</p>
   <div v-else class="field">
    <label :for="`${id}-plant`">{{ t('assets.pump.plant') }}</label>
    <select :id="`${id}-plant`" v-model="selected" :disabled="busy || !!plantId" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }">
     <option value="" :disabled="!canRunWithoutPlant">{{ plantPlaceholder }}</option>
     <option v-for="row in context.plants" :key="row.id" :value="row.id" :data-reference-title="plantHeading(row).reference ? plantHeading(row).title : undefined">{{ row.name }}</option>
    </select>
   </div>
   <p v-if="plant?.activation">{{ t('assets.pump.pendingHelp') }}</p>
  </template>
  <template #footer><div class="dialog-actions">
   <Button type="default" :disabled="busy" @click="close"><template #icon><AppIcon name="close" /></template><span>{{ t('actions.close') }}</span></Button>
   <Button v-if="canStop" type="error" :loading="pending === 'stop'" :disabled="busy || loading" @click="command('stop')"><template #icon><AppIcon name="pump" /></template><span>{{ t('assets.pump.stop') }}</span></Button>
   <Button v-if="plant?.activation" :disabled="busy || loading" @click="record"><template #icon><AppIcon name="water" /></template><span>{{ t('assets.pump.record') }}</span></Button>
   <Button v-if="canStart" type="primary" :loading="pending === 'start'" :disabled="busy || loading" @click="command('start')"><template #icon><AppIcon name="pump" /></template><span>{{ t('assets.pump.start') }}</span></Button>
  </div></template>
 </FormDialog>
 <PlantWateringDialog v-if="watering && activation && plant" :plant-id="plant.id" :name="plant.name" :pump="{ id: activation.id, name, occurredAt: activation.occurredAt }" @close="watering = false; load()" @saved="saved" @access-lost="emit('accessLost', $event)">
  <template #pump-control>
   <Message v-if="stoppable?.stopStatus === 'failed'" type="error" closable>{{ t('assets.pump.stopFailed') }}</Message>
   <Button v-if="canStop" type="error" :loading="pending === 'stop'" :disabled="busy || loading" @click="command('stop')"><template #icon><AppIcon name="pump" /></template><span>{{ t('assets.pump.stop') }}</span></Button>
   <Message v-if="error" type="error" closable>{{ t(error) }}</Message>
  </template>
 </PlantWateringDialog>
</template>
<style scoped>.field { display: grid; gap: var(--space-1-5); }.dialog-actions { flex-wrap: wrap; }</style>
