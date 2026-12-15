<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import type { SensorReport } from '../api/reports';
import { formatDateTime, instanceDisplaySettings } from '../lib/date-time';
import { hourlyRows } from '../lib/sensor-heatmap';
import { useRememberDisclosure } from '../lib/disclosure-preferences';
import DisclosureSummary from './DisclosureSummary.vue';

const props = defineProps<{ report: SensorReport }>();
const { t, locale } = useI18n();
const vRememberDisclosure = useRememberDisclosure('SensorHeatmap');
const timeZone = computed(() => instanceDisplaySettings.value.timezone);
const selected = ref('');
const opened = ref(false);
const formatter = computed(() => new Intl.NumberFormat(locale.value, { maximumFractionDigits: props.report.sensor.measurementType.decimalPlaces }));
function value(mean: number) {
 return [formatter.value.format(mean), props.report.sensor.measurementType.unit].filter(Boolean).join(' ');
}
const rows = computed(() => hourlyRows(props.report.buckets, timeZone.value));
const range = computed(() => {
 const means = rows.value.flatMap(day => day.hours.flatMap(hour => hour ? [hour.mean] : []));
 return means.length ? { min: Math.min(...means), max: Math.max(...means) } : null;
});
function intensity(mean: number) {
 const { min, max } = range.value!;
 return (min === max ? 60 : 20 + 80 * (mean - min) / (max - min)) + '%';
}
const shortDay = computed(() => new Intl.DateTimeFormat(locale.value, { timeZone: timeZone.value, month: '2-digit', day: '2-digit' }));
const grid = computed(() => rows.value.map(row => {
 const date = formatDateTime(row.start, locale.value, 'date');
 return { date: shortDay.value.format(row.start), hours: row.hours.map((hour, index) => hour && ({
  label: [date, String(index).padStart(2, '0') + ' h', value(hour.mean), t('reports.heatmapCount', hour.count)].join(' · '),
  shade: intensity(hour.mean),
 })) };
}));
const first = computed(() => grid.value.flatMap(row => row.hours).find(hour => hour)?.label);
watch([rows, locale], () => { selected.value = ''; });
function navigate(event: KeyboardEvent) {
 const step = { ArrowRight: 1, ArrowLeft: -1, ArrowUp: -24, ArrowDown: 24 }[event.key];
 const target = event.target;
 if (!step || !(target instanceof HTMLButtonElement)) return;
 const cells = Array.from(target.closest('table')!.querySelectorAll('td'));
 let index = cells.indexOf(target.closest('td')!);
 while (cells[index += step]) {
  const button = cells[index]!.querySelector('button');
  if (button) { button.focus(); event.preventDefault(); return; }
 }
}
</script>

<template>
 <details v-remember-disclosure="'sensor-history:heatmap'" class="sensor-heatmap" @toggle="opened = ($event.target as HTMLDetailsElement).open">
  <DisclosureSummary icon="calendar" :level="3">{{ t('reports.heatmap') }}</DisclosureSummary>
  <template v-if="opened && range">
   <div class="heatmap-scroll" role="region" :aria-label="t('reports.heatmap')">
    <table :aria-label="report.sensor.name" @keydown="navigate">
     <thead><tr><th scope="col">{{ t('reports.mean') }}</th><th v-for="h in 24" :key="h" scope="col">{{ String(h - 1).padStart(2, '0') }}</th></tr></thead>
     <tbody>
      <tr v-for="row in grid" :key="row.date">
       <th scope="row">{{ row.date }}</th>
       <td v-for="(hour, index) in row.hours" :key="index">
        <button v-if="hour" type="button" :tabindex="(selected || first) === hour.label ? 0 : -1" :style="{ '--intensity': hour.shade }" :aria-label="hour.label" :class="{ selected: selected === hour.label }"
         @mouseenter="selected = hour.label" @focus="selected = hour.label" @click="selected = hour.label"></button>
        <span v-else>–</span>
       </td>
      </tr>
     </tbody>
    </table>
   </div>
   <div class="legend"><span>{{ timeZone }}</span><span>{{ value(range.min) }}</span><i v-if="range.min !== range.max" aria-hidden="true"></i><span v-if="range.min !== range.max">{{ value(range.max) }}</span><span>{{ t('reports.heatmapMissing') }}</span></div>
   <output>{{ selected || t('reports.heatmapHint') }}</output>
  </template>
 </details>
</template>

<style scoped>
.sensor-heatmap { margin-top: var(--ui-content-gap); min-width: 0; }
.heatmap-scroll { overflow: auto; margin-block: var(--space-2); max-height: 18rem; scroll-padding: 2rem 0 0 5rem; }
table { width: 100%; border-collapse: separate; border-spacing: 3px; white-space: nowrap; text-align: center; font-variant-numeric: tabular-nums; }
th, td { padding: 0; font-size: .68rem; color: var(--theme-muted); text-align: center; }
th { position: sticky; background: var(--theme-surface); z-index: 1; }
th:first-child { left: 0; text-align: start; padding-inline-end: var(--space-2); }
thead th { top: 0; }
thead th:first-child { z-index: 2; }
td button, td span { display: block; min-width: 1.5rem; width: 100%; height: 1.5rem; border: 0; border-radius: .25rem; padding: 0; line-height: 1.5rem; }
td button { cursor: pointer; background: color-mix(in srgb, var(--theme-focus) var(--intensity), var(--theme-subtle)); }
td button.selected, td button:focus-visible { outline: 2px solid var(--theme-text); }
.legend, output { display: flex; align-items: center; gap: var(--space-2); flex-wrap: wrap; font-size: .75rem; color: var(--theme-muted); }
.legend span:last-child { margin-inline-start: auto; }
.legend i { width: 4rem; height: .6rem; border-radius: .25rem; background: linear-gradient(90deg, color-mix(in srgb, var(--theme-focus) 20%, var(--theme-subtle)), var(--theme-focus)); }
output { color: var(--theme-text); margin-top: var(--space-2); }
</style>
