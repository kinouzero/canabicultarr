<script setup lang="ts">
import { computed, reactive, ref, shallowRef } from 'vue';
import { NButton, NCard, NInput } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import AppIcon from '../../components/AppIcon.vue';
import CameraCapture from '../../components/CameraCapture.vue';
import FormDialog from '../../components/FormDialog.vue';
import PageTitle from '../../components/PageTitle.vue';
import { useAmbientLight } from '../../lib/ambient-light';
import { cameraReading, estimateLight, spotWidth, type LightReading, type LightReference } from '../../lib/light-meter';
import { registerModuleMessages } from '../../lib/locale-messages';
import en from '../../locales/en/light-meter.json';
import fr from '../../locales/fr/light-meter.json';

const { t, locale, mergeLocaleMessage } = useI18n();
registerModuleMessages(mergeLocaleMessage, { en: { lightMeter: en }, fr: { lightMeter: fr } });
const frame = { width: 320, height: 240, interval: 250 };
const units = [
 { id: 'lux', symbol: 'lx', icon: 'sun' },
 { id: 'ppfd', symbol: 'µmol/m²/s', icon: 'leaf' },
] as const;
type Unit = typeof units[number];
const reading = shallowRef<LightReading | null>(null);
const references = reactive<Partial<Record<Unit['id'], LightReference>>>({});
const pending = shallowRef<{ unit: Unit; reading: LightReading } | null>(null);
const input = ref('');
const value = computed(() => {
 const text = input.value.trim().replace(',', '.');
 const number = Number(text);
 return /^\d*\.?\d+$/.test(text) && Number.isFinite(number) && number > 0 ? number : null;
});
const format = computed(() => new Intl.NumberFormat(locale.value, { maximumFractionDigits: 1 }));
const { supported, selected, listening, unavailable, start, stop, useCamera } = useAmbientLight(updateReading);
const estimates = computed(() => units.filter(unit => !selected.value || unit.id !== 'lux').map(unit => ({
 ...unit, result: estimateLight(reading.value, references[unit.id]),
})));

function updateReading(next: LightReading | null) {
 if (next?.mode !== reading.value?.mode) {
  pending.value = null;
  delete references.lux;
  delete references.ppfd;
 }
 reading.value = next;
}
function measure(image: ImageData, _live: boolean, settings?: MediaTrackSettings) {
 if (!selected.value) updateReading(cameraReading(image, settings));
}
function calibrate(unit: Unit) {
 if (!reading.value?.signal) return;
 // Keep only the signal at tap time. Moving the phone to type must not shift the reference.
 pending.value = { unit, reading: reading.value };
 input.value = '';
}
function apply() {
 if (!pending.value || !value.value) return;
 references[pending.value.unit.id] = { reading: pending.value.reading, value: value.value };
 pending.value = null;
}
</script>

<template>
 <NCard :bordered="false">
  <template #header><PageTitle icon="sun">{{ t('workspaces.tabs.lightMeter') }}</PageTitle></template>
  <div class="light-meter">
   <div class="capture">
    <div class="heading">
     <h3><AppIcon :name="selected ? 'sensor' : 'camera'" />{{ t(selected ? 'lightMeter.sensor' : 'lightMeter.camera') }}</h3>
     <NButton v-if="supported" size="small" @click="selected ? useCamera() : start()">
      <template #icon><AppIcon :name="selected ? 'camera' : 'sensor'" /></template>{{ t(selected ? 'lightMeter.switchCamera' : 'lightMeter.switchSensor') }}
     </NButton>
    </div>
    <template v-if="selected">
     <section class="ambient">
      <span class="status" :class="{ live: reading }">{{ t(reading ? 'lightMeter.direct' : listening ? 'lightMeter.waiting' : 'lightMeter.stopped') }}</span>
      <div><strong data-testid="ambient-lux">{{ reading ? format.format(reading.level) : '—' }}</strong> lx</div>
      <span>{{ t('lightMeter.lux') }}</span>
     </section>
     <NButton :type="listening ? 'default' : 'primary'" @click="listening ? stop() : start()">
      <template #icon><AppIcon :name="listening ? 'close' : 'sensor'" /></template>{{ t(listening ? 'lightMeter.stop' : 'lightMeter.start') }}
     </NButton>
     <p>{{ t('lightMeter.sensorNote') }}</p>
    </template>
    <template v-else>
     <CameraCapture auto-start :live-frame="frame" @frame="measure" @streaming="!selected && updateReading(null)">
      <template #overlay>
       <div v-if="reading" class="viewfinder">
        <span class="status live">{{ t('lightMeter.live') }}</span>
        <span class="spot" :style="{ width: spotWidth * 100 + '%' }" aria-hidden="true" />
        <div class="brightness">
         <span>{{ t('lightMeter.relative') }}</span>
         <strong data-testid="brightness">{{ format.format(reading.level * 100) }} %</strong>
        </div>
       </div>
      </template>
     </CameraCapture>
     <p v-if="reading?.issue" class="warning" role="status"><AppIcon name="warning" />{{ t('lightMeter.' + reading.issue) }}</p>
    </template>
   </div>
   <div class="readings">
    <section v-for="unit in estimates" :key="unit.id" class="estimate">
     <div class="heading">
      <h3><AppIcon :name="unit.icon" />{{ t('lightMeter.' + unit.id) }}</h3>
      <span>{{ t(references[unit.id] ? 'lightMeter.estimate' : 'lightMeter.uncalibrated') }}</span>
     </div>
     <div class="metric">
      <div><strong :data-testid="'estimated-' + unit.id">{{ unit.result === null ? '—' : format.format(unit.result) }}</strong> {{ unit.symbol }}</div>
      <div class="controls">
       <NButton v-if="references[unit.id]" size="small" :title="t('lightMeter.clear')" :aria-label="t('lightMeter.clear') + ' · ' + unit.symbol" @click="delete references[unit.id]">
        <template #icon><AppIcon name="trash" /></template>
       </NButton>
       <NButton size="small" :class="{ recalibrate: !!references[unit.id] }" :disabled="!reading?.signal"
        :title="t(references[unit.id] ? 'lightMeter.adjust' : 'lightMeter.calibrate')" :aria-label="t('lightMeter.calibrationTitle', { unit: t('lightMeter.' + unit.id) })" @click="calibrate(unit)">
        <template #icon><AppIcon name="settings" /></template>{{ t(references[unit.id] ? 'lightMeter.adjust' : 'lightMeter.calibrate') }}
       </NButton>
      </div>
     </div>
    </section>
    <p v-if="!selected && reading" class="note"><AppIcon name="camera" /><span>{{ t('lightMeter.guide') }} {{ t('lightMeter.' + reading.mode) }}</span></p>
    <p class="note"><AppIcon name="info" />{{ t('lightMeter.ppfdHelp') }}</p>
    <p v-if="!supported || unavailable" class="note"><AppIcon name="sensor" />{{ t(unavailable ? 'lightMeter.fallback' : 'lightMeter.noSensor') }}</p>
    <p class="note"><AppIcon name="shield" />{{ t('lightMeter.privacy') }}</p>
   </div>
  </div>
 </NCard>
 <FormDialog v-if="pending" visible size="compact" :icon="pending.unit.icon" :title="t('lightMeter.calibrationTitle', { unit: t('lightMeter.' + pending.unit.id) })"
  :close-label="t('actions.close')" @update:visible="pending = null">
  <div class="calibration">
   <p>{{ t('lightMeter.refHelp') }}</p>
   <label for="reference-value">{{ t('lightMeter.' + pending.unit.id) }} ({{ pending.unit.symbol }})</label>
   <NInput v-model:value="input" :maxlength="12" :input-props="{ id: 'reference-value', inputmode: 'decimal', 'aria-invalid': !!input && !value }" @keydown.enter.prevent="apply" />
   <p v-if="input && !value" role="alert">{{ t('lightMeter.invalid') }}</p>
  </div>
  <template #footer>
   <NButton @click="pending = null"><template #icon><AppIcon name="close" /></template>{{ t('actions.cancel') }}</NButton>
   <NButton type="primary" :disabled="!value" @click="apply"><template #icon><AppIcon name="check" /></template>{{ t('actions.confirm') }}</NButton>
  </template>
 </FormDialog>
</template>

<style scoped>
.light-meter, .capture, .readings, .estimate, .calibration {
 display: grid; grid-template-columns: minmax(0, 1fr); align-content: start; gap: var(--ui-content-gap); min-width: 0;
}
@media (min-width: 56rem) {
 .light-meter { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--space-5, 1.25rem); }
}
h3, p { margin: 0; }
.heading, .metric, .controls, h3, .note, .warning, .status, .brightness { display: flex; align-items: center; gap: var(--space-2); }
.heading, .metric { justify-content: space-between; flex-wrap: wrap; }
h3 { font-size: 1rem; color: var(--theme-text); }
p, .heading, .metric { font-size: .88rem; line-height: 1.45; color: var(--theme-muted); }
.readings { container-type: inline-size; }
.note, .warning { align-items: flex-start; }
.readings p.note { margin-block: 0; }
.note > :first-child, .warning > :first-child { flex: none; margin-top: .18em; }
.warning { color: var(--theme-text); }
.calibration, .estimate { gap: var(--space-2); }
.estimate, .ambient {
 padding: var(--space-3); background: var(--theme-subtle); border-radius: .75rem; border: 1px solid var(--theme-border);
}
strong { font-size: 1.65rem; line-height: 1.15; color: var(--theme-text); font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.metric > div { min-width: 0; }
@container (max-width: 22rem) {
 .controls .recalibrate :deep(.n-button__content) { display: none; }
 .controls .recalibrate :deep(.n-button__icon) { margin: 0; }
}
.controls { margin-inline-start: auto; }
.ambient { display: grid; justify-items: center; align-content: center; gap: 1rem; min-height: 14rem; }
.ambient strong { font-size: clamp(2.5rem, 8vw, 4rem); }
.viewfinder { position: absolute; inset: 0; color: white; pointer-events: none; }
.status { width: fit-content; font-size: .85rem; font-weight: 600; }
.live::before { content: ''; width: .55rem; height: .55rem; background: #64d88c; border-radius: 50%; }
.viewfinder .status { position: absolute; left: .65rem; top: .65rem; background: rgb(0 0 0 / 65%); padding: .25rem .55rem; border-radius: 2rem; }
.spot { position: absolute; top: 50%; left: 50%; transform: translate(-50%, -50%); aspect-ratio: 1; border: 2px solid white; box-shadow: 0 0 0 1px #0008, inset 0 0 0 1px #0008; border-radius: .4rem; }
.brightness { position: absolute; inset: auto 0 0; justify-content: space-between; padding: 1rem .75rem .65rem; font-size: .83rem; background: linear-gradient(transparent, rgb(0 0 0 / 85%) 45%); }
.brightness strong { color: inherit; white-space: nowrap; font-size: clamp(1.15rem, 5vw, 1.65rem); }
</style>
