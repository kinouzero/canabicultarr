<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue';
import { NButton, NCard, NInput } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import AppIcon from '../../components/AppIcon.vue';
import FormDialog from '../../components/FormDialog.vue';
import PageTitle from '../../components/PageTitle.vue';
import { useAmbientLight } from '../../lib/ambient-light';
import { estimatePpfd, type PpfdReference } from '../../lib/light-meter';
import { registerModuleMessages } from '../../lib/locale-messages';
import en from '../../locales/en/light-meter.json';
import fr from '../../locales/fr/light-meter.json';

const { t, locale, mergeLocaleMessage } = useI18n();
registerModuleMessages(mergeLocaleMessage, { en: { lightMeter: en }, fr: { lightMeter: fr } });
const { supported, listening, issue, lux, start, stop } = useAmbientLight();
const reference = shallowRef<PpfdReference | null>(null);
const estimate = computed(() => estimatePpfd(lux.value, reference.value));
const pendingLux = ref<number | null>(null);
const input = ref('');
const value = computed(() => {
 const text = input.value.trim().replace(',', '.');
 const number = Number(text);
 return /^\d*\.?\d+$/.test(text) && Number.isFinite(number) && number > 0 ? number : null;
});
const format = computed(() => new Intl.NumberFormat(locale.value, { maximumFractionDigits: 1 }));
watch(listening, active => {
 if (active) return;
 pendingLux.value = reference.value = null;
 input.value = '';
});

function calibrate() {
 if (!lux.value) return;
 // Use the reading at tap time, even if the device moves while the user types.
 pendingLux.value = lux.value;
 input.value = '';
}
function apply() {
 if (!pendingLux.value || !value.value || !listening.value) return;
 reference.value = { lux: pendingLux.value, ppfd: value.value };
 pendingLux.value = null;
}
</script>

<template>
 <NCard :bordered="false">
  <template #header><PageTitle icon="sun">{{ t('workspaces.tabs.lightMeter') }}</PageTitle></template>
  <div class="light-meter" :class="{ single: issue }">
   <div class="capture">
    <h3><AppIcon name="sensor" />{{ t('lightMeter.sensor') }}</h3>
    <p v-if="issue" class="warning" role="status"><AppIcon name="warning" />{{ t('lightMeter.' + issue) }}</p>
    <section v-else class="ambient">
     <span role="status" class="status" :class="{ live: lux !== null }">{{ t(lux !== null ? 'lightMeter.direct' : listening ? 'lightMeter.waiting' : 'lightMeter.stopped') }}</span>
     <div><strong data-testid="ambient-lux">{{ lux === null ? '—' : format.format(lux) }}</strong> lx</div>
     <span>{{ t('lightMeter.lux') }}</span>
    </section>
    <NButton v-if="supported" :type="listening ? 'default' : 'primary'" @click="listening ? stop() : start()">
     <template #icon><AppIcon :name="listening ? 'close' : 'sensor'" /></template>{{ t(listening ? 'lightMeter.stop' : 'lightMeter.start') }}
    </NButton>
    <p v-if="!issue">{{ t('lightMeter.sensorNote') }}</p>
   </div>
   <div v-if="!issue" class="readings">
    <section class="estimate">
     <div class="heading">
      <h3><AppIcon name="leaf" />{{ t('lightMeter.ppfd') }}</h3>
      <span>{{ t(reference ? 'lightMeter.estimate' : 'lightMeter.uncalibrated') }}</span>
     </div>
     <div class="metric">
      <div><strong data-testid="estimated-ppfd">{{ estimate === null ? '—' : format.format(estimate) }}</strong> µmol/m²/s</div>
      <div class="controls">
       <NButton v-if="reference" size="small" :title="t('lightMeter.clear')" :aria-label="t('lightMeter.clear')" @click="reference = null">
        <template #icon><AppIcon name="trash" /></template>
       </NButton>
       <NButton size="small" :class="{ recalibrate: !!reference }" :disabled="!lux"
        :title="t(reference ? 'lightMeter.adjust' : 'lightMeter.calibrate')" :aria-label="t('lightMeter.calibrationTitle', { unit: t('lightMeter.ppfd') })" @click="calibrate">
        <template #icon><AppIcon name="settings" /></template>{{ t(reference ? 'lightMeter.adjust' : 'lightMeter.calibrate') }}
       </NButton>
      </div>
     </div>
    </section>
    <p class="note"><AppIcon name="info" />{{ t('lightMeter.ppfdHelp') }}</p>
    <p class="note"><AppIcon name="shield" />{{ t('lightMeter.privacy') }}</p>
   </div>
  </div>
 </NCard>
 <FormDialog v-if="pendingLux !== null" visible size="compact" icon="leaf" :title="t('lightMeter.calibrationTitle', { unit: t('lightMeter.ppfd') })"
  :close-label="t('actions.close')" @update:visible="pendingLux = null">
  <div class="calibration">
   <p>{{ t('lightMeter.refHelp') }} ({{ format.format(pendingLux) }} lx)</p>
   <label for="reference-value">{{ t('lightMeter.ppfd') }} (µmol/m²/s)</label>
   <NInput v-model:value="input" :maxlength="12" :input-props="{ id: 'reference-value', inputmode: 'decimal', 'aria-invalid': !!input && !value }" @keydown.enter.prevent="apply" />
   <p v-if="input && !value" role="alert">{{ t('lightMeter.invalid') }}</p>
  </div>
  <template #footer>
   <NButton @click="pendingLux = null"><template #icon><AppIcon name="close" /></template>{{ t('actions.cancel') }}</NButton>
   <NButton type="primary" :disabled="!value" @click="apply"><template #icon><AppIcon name="check" /></template>{{ t('actions.confirm') }}</NButton>
  </template>
 </FormDialog>
</template>

<style scoped>
.light-meter, .capture, .readings, .estimate, .calibration {
 display: grid; grid-template-columns: minmax(0, 1fr); align-content: start; gap: var(--ui-content-gap); min-width: 0;
}
@media (min-width: 56rem) {
 .light-meter:not(.single) { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--space-5, 1.25rem); }
}
h3, p { margin: 0; }
.heading, .metric, .controls, h3, .note, .warning, .status { display: flex; align-items: center; gap: var(--space-2); }
.heading, .metric { justify-content: space-between; flex-wrap: wrap; }
h3 { font-size: 1rem; color: var(--theme-text); }
p, .heading, .metric { font-size: .88rem; line-height: 1.45; color: var(--theme-muted); }
.readings { container-type: inline-size; }
.note, .warning { align-items: flex-start; }
.readings p.note { margin-block: 0; }
.note > :first-child, .warning > :first-child { flex: none; margin-top: .18em; }
.warning { color: var(--theme-text); padding: var(--space-3); background: var(--theme-subtle); border-radius: .75rem; }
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
.status { width: fit-content; font-size: .85rem; font-weight: 600; }
.live::before { content: ''; width: .55rem; height: .55rem; background: #64d88c; border-radius: 50%; }
</style>
