<script setup lang="ts">
import { useI18n } from 'vue-i18n';
import type { Strain } from '../api/strains';
import AppIcon from './AppIcon.vue';
import StrainGeneticsTag from './StrainGeneticsTag.vue';

defineProps<{ strain: Pick<Strain, 'classification' | 'isTriploid'> }>();
const { t } = useI18n();
</script>

<template>
 <span v-if="strain.classification || strain.isTriploid" class="photo-strain-badges">
  <StrainGeneticsTag class="photo-genetics" :classification="strain.classification" />
  <span v-if="strain.isTriploid" class="record-badge photo-triploid" :title="t('strainGenetics.triploid')"><AppIcon name="biceps" />F1</span>
 </span>
</template>

<style scoped>
.photo-strain-badges { display: inline-flex; align-items: center; gap: var(--space-1-5); min-width: 0; }
.photo-triploid { flex: 0 0 auto; gap: var(--ui-icon-gap); background: var(--theme-accent-fill); color: var(--theme-accent-text); }
</style>
