<script setup lang="ts">
import { computed } from 'vue';
import { useI18n } from 'vue-i18n';
import type { Plant } from '../api/plants';
import { actionDefinition } from '../lib/lifecycle';
import PlantStageAction from './PlantStageAction.vue';
import AppIcon from './AppIcon.vue';
import WateringNeeded from './WateringNeeded.vue';
import '../styles/expected-actions.css';
const props = defineProps<{ plant: Pick<Plant, 'phase' | 'nextAction' | 'phaseDueAt' | 'isOverdue' | 'watering'> }>();
const { t } = useI18n();
const lifecycle = computed(() => props.plant.phase !== 'maturation' && props.plant.nextAction && (props.plant.phaseDueAt || actionDefinition(props.plant.nextAction)?.target !== 'archived') ? props.plant.nextAction : null);
const watering = computed(() => props.plant.watering.status !== 'unavailable' ? props.plant.watering.need : undefined);
</script>
<template>
 <section v-if="lifecycle || watering?.needed" class="plant-expected-actions" :aria-label="t('collection.upcoming')">
  <h4 class="expected-actions-heading"><AppIcon name="clock" />{{ t('collection.upcoming') }}</h4>
  <PlantStageAction v-if="lifecycle" :plant="plant" :action="lifecycle" />
  <WateringNeeded :need="watering" />
 </section>
</template>
