<script setup lang="ts">
import { computed, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import type { TrichomeAnalysis } from '../lib/trichome-analysis';
import AppSwitch from './AppSwitch.vue';

const props = defineProps<{ analysis: TrichomeAnalysis; image: string; live?: boolean }>();
const { t, locale } = useI18n();
const markers = ref(true);
const viewBox = ref('');
const colors = { clear: '#61cafa', milky: '#fff', amber: '#f5ae3d', unknown: '#dc92fd' };
const rows = computed(() => {
 const heads = props.analysis.heads;
 const percent = new Intl.NumberFormat(locale.value, { style: 'percent', maximumFractionDigits: 1 });
 return Object.entries(colors).map(([kind, color]) => {
  const count = heads.filter(head => head.kind === kind).length;
  return { kind, color, count, share: percent.format(count / (heads.length || 1)) };
 });
});
function measure(event: Event) {
 const photo = event.target as HTMLImageElement;
 viewBox.value = '0 0 ' + photo.naturalWidth + ' ' + photo.naturalHeight;
}
</script>

<template>
 <div class="result">
  <div v-if="image" class="preview">
   <div class="photo">
    <img :src="image" :alt="t('trichomes.photo')" @load="measure" />
    <svg v-if="markers && viewBox" :viewBox="viewBox" aria-hidden="true">
     <circle v-for="head in analysis.heads" :key="head.x + '-' + head.y" :cx="head.x" :cy="head.y" :r="head.radius"
      :stroke="colors[head.kind]" fill="none" stroke-width="1.5" vector-effect="non-scaling-stroke" />
    </svg>
   </div>
   <AppSwitch v-if="analysis.heads.length" v-model="markers">{{ t('trichomes.markers') }}</AppSwitch>
  </div>
  <div class="summary" :aria-live="live ? 'off' : 'polite'">
   <strong>{{ t('trichomes.stage.' + (analysis.stage ?? 'unknown')) }}</strong>
   <span>{{ t('trichomes.quality.' + analysis.quality) }}</span>
   <span v-if="analysis.issue">{{ t('trichomes.issue.' + analysis.issue) }}</span>
   <template v-if="analysis.heads.length">
    <span>{{ t('trichomes.count', { total: analysis.heads.length }) }}</span>
    <dl>
     <div v-for="row in rows" :key="row.kind">
      <dt><i :style="{ background: row.color }" />{{ t('trichomes.kind.' + row.kind) }}</dt>
      <dd>{{ row.count }} · {{ row.share }}</dd>
     </div>
    </dl>
   </template>
  </div>
 </div>
</template>

<style scoped>
.result { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 17rem), 1fr)); gap: var(--ui-content-gap); align-items: center; }
.photo { position: relative; }
.photo img { display: block; width: 100%; max-height: 48vh; object-fit: contain; border-radius: .65rem; }
.photo svg { position: absolute; inset: 0; width: 100%; height: 100%; pointer-events: none; filter: drop-shadow(0 0 1px #000); }
.summary { display: grid; padding: var(--space-3); background: var(--theme-subtle); border-radius: .7rem; gap: var(--space-2); font-size: .86rem; }
.summary strong { font-size: 1rem; }
dl, dd { margin: 0; font-variant-numeric: tabular-nums; }
dl div, dt { display: flex; align-items: center; gap: var(--space-1-5); flex-wrap: wrap; }
dl div { justify-content: space-between; padding-block: var(--space-1); }
dt i { width: .75rem; height: .75rem; border-radius: 50%; border: 1px solid #53615f; }
</style>
