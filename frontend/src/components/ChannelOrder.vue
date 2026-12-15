<script setup lang="ts">
import { useI18n } from 'vue-i18n';
import { vReorder } from '../lib/reorder';
import ListActionButton from './ListActionButton.vue';

const props = defineProps<{
 title: string;
 readings: { sensorId: string; sensorName: string; device: { name: string } }[];
 disabled?: boolean;
}>();
const emit = defineEmits<{ move: [id: string, direction: number] }>();
const { t } = useI18n();
function reorder(index: number, offset: number) {
 const row = props.readings[index];
 if (row && !props.disabled) emit('move', row.sensorId, offset);
}
</script>

<template>
  <section class="tile-order" :aria-label="title">
   <h3>{{ title }}</h3>
   <ol v-reorder="reorder">
    <li v-for="(reading, index) in readings" :key="reading.sensorId">
     <span :data-grip="disabled ? undefined : true" class="tile-order-number" aria-hidden="true">{{ index + 1 }}</span>
     <span class="tile-order-name"><strong :title="reading.sensorName">{{ reading.sensorName }}</strong><small :title="reading.device.name">{{ reading.device.name }}</small></span>
     <span class="tile-order-actions">
      <ListActionButton icon="chevron" class="tile-order-up" :label="t('assets.moveTileUp', { name: reading.sensorName })" :disabled="disabled || index === 0" @click="emit('move', reading.sensorId, -1)" />
      <ListActionButton icon="chevron" :label="t('assets.moveTileDown', { name: reading.sensorName })" :disabled="disabled || index === readings.length - 1" @click="emit('move', reading.sensorId, 1)" />
     </span>
    </li>
   </ol>
  </section>
</template>

<style scoped>
.tile-order { min-width: 0; }
.tile-order-number { display: grid; place-items: center; min-width: 1.65rem; height: 1.65rem; padding-inline: var(--space-1); border-radius: 2rem; background: var(--theme-surface); color: var(--theme-text); font-size: .75rem; font-weight: 600; font-variant-numeric: tabular-nums; }
.tile-order h3 { margin: 0 0 var(--space-2); font-size: .82rem; }
.tile-order ol { display: grid; gap: var(--space-2); list-style: none; margin: 0; padding: 0; }
.tile-order li { display: flex; align-items: center; gap: var(--space-2); padding: var(--space-2); border-radius: .5rem; background: var(--theme-subtle); }
.tile-order-name { display: grid; flex: 1; gap: var(--space-1); min-width: 0; }
.tile-order-name strong, .tile-order-name small { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.tile-order-name strong { font-size: .78rem; font-weight: 600; }
.tile-order-name small { color: var(--theme-muted); font-size: .7rem; }
.tile-order-actions { display: flex; gap: var(--space-1); flex-shrink: 0; }
.tile-order-up :deep(svg) { transform: rotate(180deg); }
</style>
