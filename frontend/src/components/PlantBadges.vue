<script setup lang="ts">
import { phaseKeys } from '../lib/lifecycle';
import { useI18n } from 'vue-i18n';
import type { Plant } from '../api/plants';
import AppIcon from './AppIcon.vue';
import StrainCardBadges from './StrainCardBadges.vue';
import StrainReferenceTag from './StrainReferenceTag.vue';

defineProps<{ plant: Pick<Plant, 'strain' | 'phase' | 'isMother' | 'isCutting'> }>();
const { t } = useI18n();
</script>

<template>
 <StrainCardBadges :strain="plant.strain">
  <StrainReferenceTag class="record-badge" :strain="plant.strain" />
  <span v-if="plant.isMother" class="record-badge"><AppIcon name="leaf" />{{ t('plants.propagation.mother') }}</span>
  <span v-if="phaseKeys.includes('cutting') && plant.isCutting && plant.phase !== 'cutting'" class="record-badge"><AppIcon name="sprout" />{{ t('plants.propagation.cutting') }}</span>
 </StrainCardBadges>
</template>
