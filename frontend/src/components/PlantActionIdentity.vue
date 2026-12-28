<script setup lang="ts">
import { plantTitle, type PlantIdentity } from '../lib/plant-title';

defineProps<{ plant: PlantIdentity }>();
</script>

<template>
 <span class="plant-action-identity">
  <strong>{{ plantTitle(plant) }}</strong>
  <span class="record-reference card-reference" :title="plant.id">#{{ plant.id.slice(0, 8) }}</span>
 </span>
</template>

<style scoped>
.plant-action-identity { display: block; min-width: 0; overflow-wrap: anywhere; }
</style>
