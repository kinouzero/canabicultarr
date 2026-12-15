<script setup lang="ts">
import { computed } from 'vue';
const props = defineProps<{ values: number[] }>();
const points = computed(() => {
 const low = Math.min(...props.values);
 const range = Math.max(...props.values) - low;
 return props.values.map((value, i) => [1 + i * 58 / (props.values.length - 1), range ? 17 - 16 * (value - low) / range : 9].join(',')).join(' ');
});
</script>
<template>
 <svg class="sensor-sparkline" viewBox="0 0 60 18" aria-hidden="true" focusable="false">
  <polyline :points="points" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" />
 </svg>
</template>
<style scoped>
.sensor-sparkline { margin-inline-start: auto; min-width: 0; width: min(36%, 4.25rem); height: 1.25rem; color: var(--theme-focus); align-self: center; }
</style>
