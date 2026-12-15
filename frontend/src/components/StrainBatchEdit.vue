<script setup lang="ts">
import { computed, ref, shallowRef, useId } from 'vue';
import { NButton, NInput } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import { ApiError } from '../api/auth';
import { seedTypes, strainsApi, type SeedType, type Strain, type StrainTraitChanges } from '../api/strains';
import { useFeedback } from '../lib/feedback';
import AppIcon from './AppIcon.vue';
import FormDialog from './FormDialog.vue';

const props = defineProps<{ rows: Strain[]; disabled: boolean }>();
const emit = defineEmits<{ applied: [ids: string[]]; accessLost: [cause: ApiError] }>();
const { t, locale } = useI18n();
const selectLabels = computed(() => ({ filter: t('selectControl.filter'), empty: t('selectControl.empty'), searchable: false }));
const feedback = useFeedback();
const formId = useId();
const pending = shallowRef<Strain[]>([]);
const busy = ref(false);
const error = ref('');
const flags = { is_triploid: 'catalog.triploid', is_f1: 'strainGenetics.f1' } as const;
const descriptions = { lineage: 'catalog.lineage', aroma: 'catalog.aroma', reported_effects: 'catalog.reportedEffects' } as const;
const traitLabels: Record<keyof StrainTraitChanges, string> = {
 ...flags, ...descriptions, classification: 'catalog.genetics', seed_type: 'strainGenetics.seedType',
 thc: 'catalog.thc', cbd: 'catalog.cbd', theoretical_yield: 'catalog.theoreticalYield', source_url: 'catalog.sourceUrl',
};
function emptyForm() {
 return {
  classification: '', seed_type: '' as SeedType | '' | 'clear', is_triploid: '', is_f1: '',
  thc: '', cbd: '', theoretical_yield: '', lineage: '', aroma: '', reported_effects: '', source_url: '',
 };
}
const form = ref(emptyForm());
const changes = computed(() => {
 const values = form.value;
 const patch: StrainTraitChanges = {};
 if (values.classification) patch.classification = values.classification === 'clear' ? null : values.classification;
 if (values.seed_type) patch.seed_type = values.seed_type === 'clear' ? null : values.seed_type;
 for (const key of ['is_triploid', 'is_f1'] as const) {
  if (values[key]) patch[key] = values[key] === '1';
 }
 for (const key of ['thc', 'cbd', 'theoretical_yield', 'lineage', 'aroma', 'reported_effects', 'source_url'] as const) {
  const value = String(values[key]).trim();
  if (value) patch[key] = value;
 }
 return patch;
});
const summary = computed(() => {
 const keys = Object.keys(changes.value) as (keyof StrainTraitChanges)[];
 if (!keys.length) return '';
 const fields = new Intl.ListFormat(locale.value, { style: 'short' }).format(keys.map(key => t(traitLabels[key])));
 return t('catalog.batch.summary', { fields }, pending.value.length);
});
const canSave = computed(() => !busy.value && Object.keys(changes.value).length > 0);

function open() {
 form.value = emptyForm();
 error.value = '';
 pending.value = [...props.rows];
}
async function apply() {
 if (!canSave.value || !pending.value.length) return;
 busy.value = true;
 error.value = '';
 try {
  await strainsApi.updateTraits(pending.value, changes.value);
  const ids = pending.value.map(row => row.id);
  pending.value = [];
  feedback.success(t('catalog.batch.success', ids.length));
  emit('applied', ids);
 } catch (cause) {
  if (cause instanceof ApiError && [401, 403].includes(cause.status)) {
   pending.value = [];
   emit('accessLost', cause);
  } else if (cause instanceof ApiError && cause.status === 409) error.value = t('catalog.batch.conflict');
  else if (cause instanceof ApiError && cause.status === 422) {
   error.value = t(cause.fields['changes.source_url'] ? 'catalog.validation.url' : cause.fields['changes.theoretical_yield'] ? 'catalog.validation.yield' : 'catalog.validation.invalid');
  } else error.value = t('auth.errors.requestFailed');
 } finally {
  busy.value = false;
 }
}
</script>

<template>
 <NButton :aria-label="t('catalog.batch.edit')" :disabled="disabled || !rows.length" @click="open">
  <template #icon><AppIcon name="edit" /></template>{{ t('modalSections.characteristics') }}
 </NButton>
 <FormDialog v-if="pending.length" visible :title="t('catalog.batch.title', pending.length)" :close-label="t('actions.cancel')"
  :busy="busy" :error="error" @update:visible="pending = []">
  <form :id="formId" class="dialog-form batch-traits" @submit.prevent="apply">
   <p>{{ t('catalog.batch.help') }}</p>
   <div class="trait-grid">
    <div class="field">
     <label for="batch-classification">{{ t('catalog.genetics') }}</label>
     <select id="batch-classification" v-model="form.classification" v-app-select="selectLabels" :disabled="busy">
      <option value="">{{ t('catalog.batch.keep') }}</option>
      <option v-for="value in ['indica', 'sativa', 'hybrid']" :key="value" :value="value">{{ t('catalog.classificationValues.' + value) }}</option>
      <option value="clear">{{ t('catalog.batch.clear') }}</option>
     </select>
    </div>
    <div class="field">
     <label for="batch-seed_type">{{ t('strainGenetics.seedType') }}</label>
     <select id="batch-seed_type" v-model="form.seed_type" v-app-select="selectLabels" :disabled="busy">
      <option value="">{{ t('catalog.batch.keep') }}</option>
      <option v-for="type in seedTypes" :key="type" :value="type">{{ t('strainGenetics.seedTypes.' + type) }}</option>
      <option value="clear">{{ t('catalog.batch.clear') }}</option>
     </select>
    </div>
    <div class="field" v-for="(label, key) in flags" :key="key">
     <label :for="'batch-' + key">{{ t(label) }}</label>
     <select :id="'batch-' + key" v-model="form[key]" v-app-select="selectLabels" :disabled="busy">
      <option value="">{{ t('catalog.batch.keep') }}</option>
      <option value="1">{{ t('catalog.batch.yes') }}</option>
      <option value="0">{{ t('catalog.batch.no') }}</option>
     </select>
    </div>
   </div>
   <div class="trait-grid additional">
    <div v-for="key in (['thc', 'cbd'] as const)" :key="key" class="field">
     <label :for="'batch-' + key">{{ t('catalog.' + key) }}</label>
     <NInput v-model:value="form[key]" :input-props="{ id: 'batch-' + key }" :placeholder="t('catalog.batch.keep')" :disabled="busy" maxlength="120" />
    </div>
    <div class="field">
     <label for="batch-theoretical_yield">{{ t('catalog.theoreticalYield') }} (g/m²)</label>
     <input id="batch-theoretical_yield" type="number" v-model="form.theoretical_yield" min="0" max="99999999.99" step="0.01" :placeholder="t('catalog.batch.keep')" :disabled="busy" />
    </div>
    <div v-for="(label, key) in descriptions" :key="key" class="field">
     <label :for="'batch-' + key">{{ t(label) }}</label>
     <NInput type="textarea" v-model:value="form[key]" :input-props="{ id: 'batch-' + key }" :placeholder="t('catalog.batch.keep')" :disabled="busy" :rows="2" maxlength="2000" />
    </div>
   </div>
   <div class="field">
    <label for="batch-source_url">{{ t('catalog.sourceUrl') }}</label>
    <input id="batch-source_url" v-model="form.source_url" type="url" maxlength="2000" :placeholder="t('catalog.batch.keep')" :disabled="busy" />
   </div>
  </form>
  <template #footer>
   <div class="dialog-actions">
    <span v-if="summary" class="batch-summary" role="status">{{ summary }}</span>
    <NButton :disabled="busy" @click="pending = []"><template #icon><AppIcon name="close" /></template>{{ t('actions.cancel') }}</NButton>
    <NButton type="primary" attr-type="submit" :form="formId" :disabled="!canSave" :loading="busy"><template #icon><AppIcon name="check" /></template>{{ t('actions.apply') }}</NButton>
   </div>
  </template>
 </FormDialog>
</template>

<style scoped>
.batch-summary { flex: 1 1 15rem; min-width: 0; margin-inline-end: auto; font-size: .75rem; color: var(--theme-muted); overflow-wrap: anywhere; }
.trait-grid { display: grid; min-width: 0; gap: var(--ui-content-gap); grid-template-columns: repeat(auto-fit, minmax(min(100%, 16rem), 1fr)); align-items: end; }
.additional { grid-template-columns: repeat(auto-fit, minmax(min(100%, 12rem), 1fr)); }
</style>
