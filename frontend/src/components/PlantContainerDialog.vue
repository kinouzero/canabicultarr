<script setup lang="ts">
import { computed, ref, useId } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton } from 'naive-ui';
import { ApiError } from '../api/auth';
import { plantsApi, type Plant } from '../api/plants';
import { phaseLabel } from '../lib/lifecycle';
import { containerError, containerPayload, emptyInventoryDraft } from '../lib/plant-inventory';
import { useUnsavedChanges } from '../lib/unsaved-changes';
import AppIcon from './AppIcon.vue';
import DiscardChangesDialog from './DiscardChangesDialog.vue';
import FormDialog from './FormDialog.vue';
import PlantActionIdentity from './PlantActionIdentity.vue';
import PlantContainerFields from './PlantContainerFields.vue';

const props = defineProps<{ plant: Plant }>();
const emit = defineEmits<{ close: []; saved: [plant: Plant]; accessLost: [cause: ApiError] }>();
const { t, te } = useI18n();
const id = useId();
const requestId = crypto.randomUUID();
const draft = ref(emptyInventoryDraft());
draft.value.currentContainer = props.plant.container;
const loading = ref(false);
const saving = ref(false);
const error = ref('');
const selection = computed(() => containerPayload(draft.value));
const canSave = computed(() => !!selection.value && !loading.value && !saving.value &&
 !containerError(draft.value, !!props.plant.canChangeContainer));
const unsaved = useUnsavedChanges(computed(() => !!selection.value), saving);

async function close() {
 if (await unsaved.confirmDiscard()) emit('close');
}
function fail(cause: unknown) {
 if (cause instanceof ApiError && [401, 403].includes(cause.status)) return emit('accessLost', cause);
 const key = cause instanceof ApiError && (Object.values(cause.fields).flat()[0] ?? cause.code);
 error.value = key && te(key) ? t(key) : t('auth.errors.requestFailed');
}
async function save() {
 if (!selection.value || !canSave.value) return;
 saving.value = true;
 error.value = '';
 try {
  const updated = await plantsApi.changeContainer(props.plant, requestId, selection.value);
  emit('saved', updated);
 } catch (cause) { fail(cause); }
 finally { saving.value = false; }
}
</script>

<template>
 <FormDialog visible size="compact" icon="pot" :title="t(plant.container ? 'plants.containers.change' : 'plants.containers.assign')" :close-label="t('actions.close')" :busy="saving" :error="error" @update:visible="close">
  <form :id="id" class="dialog-form" @submit.prevent="save">
   <div class="context">
    <PlantActionIdentity :plant="plant" />
    <small class="record-note">{{ t('plants.containers.unchanged', { stage: phaseLabel(plant.phase, t) }) }}</small>
   </div>
   <PlantContainerFields v-model="draft" v-model:loading="loading" :disabled="saving" standalone @failure="fail" />
  </form>
  <template #footer>
   <div class="dialog-actions">
    <NButton :disabled="saving" @click="close"><template #icon><AppIcon name="close" /></template>{{ t('actions.cancel') }}</NButton>
    <NButton type="primary" attr-type="submit" :form="id" :loading="saving" :disabled="!canSave">
     <template #icon><AppIcon name="save" /></template>{{ t('actions.save') }}
    </NButton>
   </div>
  </template>
 </FormDialog>
 <DiscardChangesDialog v-if="unsaved.pending.value" @decision="unsaved.finish" />
</template>

<style scoped>
.context { display: grid; gap: var(--space-1); min-width: 0; }
.context .plant-action-identity { display: flex; flex-wrap: wrap; align-items: baseline; gap: var(--space-1) var(--space-2); }
.context :deep(.record-reference) { margin-top: 0; }
</style>
