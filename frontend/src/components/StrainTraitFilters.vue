<script setup lang="ts">
import { useI18n } from 'vue-i18n';
import { seedTypes, type StrainFilters } from '../api/strains';

defineProps<{ prefix: string; disabled?: boolean }>();
const triploid = defineModel<StrainFilters['triploid']>('triploid', { required: true });
const f1 = defineModel<StrainFilters['f1']>('f1', { required: true });
const seedType = defineModel<StrainFilters['seedType']>('seedType', { required: true });
const flags = [{ key: 'triploid', model: triploid }, { key: 'f1', model: f1 }];
const { t } = useI18n();
</script>

<template>
 <div v-for="field in flags" :key="field.key" class="field filter-field">
  <label :for="prefix + '-' + field.key + '-filter'">{{ t('strainGenetics.' + field.key) }}</label>
  <select :id="prefix + '-' + field.key + '-filter'" v-model="field.model.value" :disabled="disabled" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }">
   <option value="">{{ t('strainGenetics.allPloidies') }}</option>
   <option value="1">{{ t('strainGenetics.' + field.key + 'Only') }}</option>
   <option value="0">{{ t(field.key === 'f1' ? 'strainGenetics.nonF1Only' : 'strainGenetics.nonTriploidOnly') }}</option>
  </select>
 </div>
 <div class="field filter-field">
  <label :for="prefix + '-seed-type-filter'">{{ t('strainGenetics.seedType') }}</label>
  <select :id="prefix + '-seed-type-filter'" v-model="seedType" :disabled="disabled" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }">
   <option value="">{{ t('strainGenetics.allPloidies') }}</option>
   <option v-for="type in seedTypes" :key="type" :value="type">{{ t('strainGenetics.seedTypes.' + type) }}</option>
  </select>
 </div>
</template>
