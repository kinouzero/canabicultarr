<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import Chart from 'chart.js/auto';
import type { ChartConfiguration, Plugin } from 'chart.js';
import { instanceTheme, type PaletteKey } from '../lib/theme';
import { appearanceIsDark } from '../lib/appearance';
export interface InsightSeries { label: string; values: (number | null)[]; color?: string }
const props = withDefaults(defineProps<{ label: string; labels: string[]; series: InsightSeries[]; type?: 'line' | 'bar' | 'doughnut'; horizontal?: boolean; unit?: string | null; sliceColors?: PaletteKey[]; limits?: { value: number; label: string; tone: PaletteKey }[] }>(), { type: 'line' });
const { locale } = useI18n();
const palette = computed(() => instanceTheme.value[appearanceIsDark.value ? 'dark' : 'light']);
const colors = computed(() => [palette.value.accent, palette.value.info, palette.value.warning, palette.value.success, palette.value.danger, palette.value.muted]);
const slices = computed(() => props.type !== 'doughnut' ? [] : props.labels.map((label, index) => {
 const tone = props.sliceColors?.[index];
 return { label, count: props.series[0]?.values[index] ?? 0, color: tone ? palette.value[tone] : colors.value[index % colors.value.length]! };
}));
const total = computed(() => slices.value.reduce((sum, item) => sum + item.count, 0));
const data = computed(() => ({ labels: props.labels, datasets: props.series.map((series, index) => {
 const color = series.color ?? colors.value[index % colors.value.length]!;
 return { label: series.label, data: series.values, borderColor: props.type === 'doughnut' ? palette.value.surface : color, backgroundColor: props.type === 'doughnut' ? slices.value.map(item => item.color) : props.type === 'bar' ? color : `${color}22`, borderWidth: 2, fill: props.type === 'line' && props.series.length === 1, tension: .2, pointRadius: 1.5, pointHitRadius: 12, spanGaps: false };
}) }));
const referenceLines: Plugin = {
 id: 'sensor-limits',
 afterDatasetsDraw({ ctx, chartArea, scales }) {
  if (!props.limits?.length || !scales.y) return;
  ctx.save();
  ctx.setLineDash([5, 4]);
  ctx.lineWidth = 1.5;
  for (const limit of props.limits) {
   const y = scales.y.getPixelForValue(limit.value);
   ctx.strokeStyle = palette.value[limit.tone];
   ctx.beginPath();
   ctx.moveTo(chartArea.left, y);
   ctx.lineTo(chartArea.right, y);
   ctx.stroke();
  }
  ctx.restore();
 },
};
const limitRange = computed(() => {
 const limits = props.limits?.map(item => item.value);
 return limits?.length ? { suggestedMin: Math.min(...limits), suggestedMax: Math.max(...limits) } : {};
});
const options = computed(() => ({ responsive: true, maintainAspectRatio: false, animation: false as const, locale: document.documentElement.lang || 'en', indexAxis: props.horizontal ? 'y' as const : 'x' as const,
 plugins: { legend: { display: props.series.length > 1, position: 'bottom' as const, labels: { color: palette.value.text, usePointStyle: true, boxWidth: 8 } }, tooltip: { callbacks: { label: (context: { dataset: { label?: string }; formattedValue: string }) => `${context.dataset.label}: ${context.formattedValue}${props.unit ? ` ${props.unit}` : ''}` } } },
 ...(props.type === 'doughnut' ? { cutout: '74%' } : { scales: { x: { grid: { display: !!props.horizontal, color: palette.value.border }, ticks: { color: palette.value.muted, maxTicksLimit: 8, maxRotation: 0, autoSkipPadding: 20 } }, y: { ...limitRange.value, beginAtZero: props.type === 'bar', grid: { color: palette.value.border, display: !props.horizontal }, ticks: { color: palette.value.muted, maxTicksLimit: 7 }, title: { display: !!props.unit && !props.horizontal, text: props.unit ?? '', color: palette.value.muted } } } })
}));
const canvas = ref<HTMLCanvasElement | null>(null);
let chart: Chart | null = null;
function render() {
 chart?.destroy(); chart = null;
 if (!canvas.value?.isConnected) return;
 chart = new Chart(canvas.value, { type: props.type, data: data.value, options: options.value, plugins: [referenceLines] } as ChartConfiguration);
}
onMounted(render);
watch([data, options, () => props.type], render, { flush: 'post' });
onBeforeUnmount(() => { chart?.destroy(); chart = null; });
</script>
<template>
 <figure class="insight-chart" :class="{ breakdown: slices.length }">
  <div class="chart-canvas">
   <canvas ref="canvas" role="img" :aria-label="label" />
   <strong v-if="slices.length" aria-hidden="true">{{ total.toLocaleString(locale) }}</strong>
  </div>
  <figcaption v-if="slices.length">
   <ul>
    <li v-for="(slice, index) in slices" :key="index">
     <i :style="{ backgroundColor: slice.color }" aria-hidden="true"></i>
     <span>{{ slice.label }}</span>
     <b>{{ slice.count.toLocaleString(locale) }}</b>
    </li>
   </ul>
  </figcaption>
  <figcaption v-else>
   <div v-if="limits?.length" class="chart-limits">
    <span v-for="limit in limits" :key="limit.label"><i :style="{ borderColor: palette[limit.tone] }" aria-hidden="true"></i>{{ limit.label }}</span>
   </div>
   {{ label }}
  </figcaption>
 </figure>
</template>
<style scoped>
.chart-limits, .chart-limits span { display: flex; align-items: center; gap: var(--space-2); flex-wrap: wrap; }
.chart-limits { margin-block-end: var(--space-2); color: var(--theme-text); gap: var(--ui-content-gap); }
.chart-limits i { width: 1.25rem; border-top: 2px dashed; }
.insight-chart { min-width: 0; margin: var(--space-3) 0 0; } .insight-chart .chart-canvas { height: 18rem; position: relative; } .insight-chart :deep(canvas) { max-width: 100%; } figcaption { font-size: .7rem; color: var(--theme-muted); margin-top: var(--space-2); }
@media(max-width: 600px) { .insight-chart .chart-canvas { height: 15rem; } }
.breakdown { display: flex; align-items: center; flex-wrap: wrap; gap: var(--ui-content-gap); }
.insight-chart.breakdown .chart-canvas { width: min(42%, 8rem); height: auto; aspect-ratio: 1; margin-inline: auto; }
.breakdown .chart-canvas strong { position: absolute; inset: 0; display: grid; place-items: center; font-size: 1.2rem; pointer-events: none; }
.breakdown figcaption { flex: 1 1 7rem; min-width: 0; margin: 0; }
.breakdown ul { display: grid; gap: var(--space-1); margin: 0; padding: 0; list-style: none; }
.breakdown li { display: flex; gap: var(--ui-icon-gap); align-items: center; overflow-wrap: anywhere; font-size: .75rem; }
.breakdown i { width: .55rem; height: .55rem; border-radius: 50%; flex: none; }
.breakdown b { margin-inline-start: auto; color: var(--theme-text); font-variant-numeric: tabular-nums; }
</style>
