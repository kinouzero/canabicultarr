<script setup lang="ts">
import { computed } from 'vue';
import { plantHeading, type PlantIdentity } from '../lib/plant-title';

const props = defineProps<{ plant: PlantIdentity }>();
const heading = computed(() => plantHeading(props.plant));
</script>

<template>
 <slot :title="heading.title"><span>{{ heading.title }}</span></slot>
 <span v-if="heading.reference" class="record-reference card-reference" :title="heading.reference">#{{ heading.reference.slice(0, 8) }}</span>
</template>
