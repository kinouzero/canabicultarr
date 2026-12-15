<script setup lang="ts">
import { useI18n } from 'vue-i18n';
import type { Durations } from '../api/strains';
import { durationLabel, phaseLabel } from '../lib/lifecycle';
import PlantPhaseIcon from './PlantPhaseIcon.vue';

defineProps<{
 entries: [string, number | null][];
 current?: string;
 originals?: Partial<Durations>;
 strainOverrides?: Partial<Durations>;
}>();
const { t } = useI18n();
</script>

<template>
 <dl class="record-duration-grid">
  <div v-for="[key, days] in entries" :key="key" :aria-current="key === current ? 'step' : undefined">
   <dt><PlantPhaseIcon :phase="key" />{{ phaseLabel(key, t) }}</dt>
   <dd>
    {{ durationLabel(days, t) }}
    <small v-if="strainOverrides">{{ t(strainOverrides[key] == null ? 'catalog.inherited' : 'catalog.customized') }}</small>
    <small v-else-if="days != null && originals?.[key] != null">{{ t('plants.durationOriginal', { duration: durationLabel(originals[key], t) }) }}</small>
   </dd>
  </div>
 </dl>
</template>

<style scoped>
.record-duration-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 19rem), 1fr)); gap: var(--space-2); margin: var(--ui-content-gap) 0 0; }
.record-duration-grid > div { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-1) var(--ui-control-gap); padding: var(--space-2) var(--space-3); background: var(--theme-subtle); border-radius: .55rem; min-width: 0; }
.record-duration-grid [aria-current] { background: color-mix(in srgb, var(--theme-accent) 12%, var(--theme-surface)); box-shadow: inset 3px 0 var(--theme-accent); }
dt { display: inline-flex; align-items: center; gap: var(--ui-icon-gap); font-size: .78rem; font-weight: 500; color: var(--theme-muted); overflow-wrap: anywhere; }
dd { margin: 0 0 0 auto; font-variant-numeric: tabular-nums; color: var(--theme-text); font-size: .82rem; font-weight: 600; text-align: end; }
dd small { display: block; font-size: .68rem; font-weight: 500; color: var(--theme-muted); margin-top: var(--space-1); }
</style>
