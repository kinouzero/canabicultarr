<script setup lang="ts">
import type { Plant } from '../api/plants';
import { plantTitle } from '../lib/plant-title';

defineProps<{ plant: Pick<Plant, 'id' | 'name' | 'givenName' | 'strain'> }>();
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
