<script setup lang="ts">
import { useI18n } from 'vue-i18n';
import type { TriploidFilter } from '../api/strains';

defineProps<{ id: string; disabled?: boolean }>();
const model = defineModel<TriploidFilter>({ required: true });
const { t } = useI18n();
</script>

<template>
 <div class="field filter-field">
  <label :for="id">{{ t('strainGenetics.triploid') }}</label>
  <select :id="id" v-model="model" :disabled="disabled" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }">
   <option value="">{{ t('strainGenetics.allPloidies') }}</option>
   <option value="1">{{ t('strainGenetics.triploidOnly') }}</option>
   <option value="0">{{ t('strainGenetics.nonTriploidOnly') }}</option>
  </select>
 </div>
</template>
