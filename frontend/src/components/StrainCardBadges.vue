<script setup lang="ts">
import { useI18n } from 'vue-i18n';
import type { Strain } from '../api/strains';
import '../styles/record-badges.css';
import AppIcon from './AppIcon.vue';
import StrainGeneticsTag from './StrainGeneticsTag.vue';

defineProps<{ strain: Pick<Strain, 'classification' | 'isTriploid' | 'isF1' | 'seedType'> }>();
const { t } = useI18n();
</script>

<template>
 <span v-if="$slots.default || strain.classification || strain.isTriploid || strain.isF1 || strain.seedType" class="strain-badges">
  <slot />
  <StrainGeneticsTag :classification="strain.classification" />
  <span v-if="strain.isTriploid" class="record-badge"><AppIcon name="triploid" />{{ t('strainGenetics.triploid') }}</span>
  <span v-if="strain.isF1" class="record-badge"><AppIcon name="biceps" />{{ t('strainGenetics.f1') }}</span>
  <span v-if="strain.seedType" class="record-badge"><AppIcon name="seed" />{{ t('strainGenetics.seedTypes.' + strain.seedType) }}</span>
 </span>
</template>
