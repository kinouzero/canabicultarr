<script setup lang="ts">
import PlantActionIdentity from './PlantActionIdentity.vue';
import { computed, ref, useId } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton, NInput, NSelect } from 'naive-ui';
import { ApiError } from '../api/auth';
import { plantsApi, type Plant, type PlantEvent, type PlantEventCorrection, type PlantRevision, type RevisionValues } from '../api/plants';
import type { Page } from '../api/types';
import { formatDateTime, instanceDate, instanceDateInput } from '../lib/date-time';
import { builtInMaintenanceTypes, maintenanceLabel } from '../lib/plant-maintenance';
import AppIcon from './AppIcon.vue';
import AppSwitch from './AppSwitch.vue';
import CollectionPagination from './CollectionPagination.vue';
import FormDialog from './FormDialog.vue';

const props = defineProps<{ plant: Plant; event: PlantEvent; action: string; actionIcon: string }>();
const emit = defineEmits<{ close: []; saved: [removed: boolean]; accessLost: [cause: ApiError] }>();
const { t, te, locale } = useI18n();
const id = useId();
// Keep the version that was displayed when the form opened, even if the record refreshes.
const { plant, event } = props;
const editable = plant.phase !== 'archived';
const originalDate = instanceDateInput(new Date(event.occurredAt)).slice(0, 16);
const occurredAt = ref(originalDate);
const removing = ref(false);
const comment = ref(event.comment ?? '');
const reason = ref('');
const type = ref(event.maintenance?.type ?? '');
const customTypes = ref<string[]>([]);
const types = computed(() => [...new Set([...builtInMaintenanceTypes, ...customTypes.value, 'other', event.maintenance?.type, type.value])]
 .filter((name): name is string => !!name).map(value => ({ value, label: maintenanceLabel(value, t) })));
const volume = ref(event.watering?.waterLiters ?? '');
const fertilized = ref(event.watering?.withProducts ?? false);
const products = ref((event.watering?.restorableFertilizers ?? event.watering?.fertilizers ?? event.substrates ?? []).map(row => {
 const amount = 'dosePerLiter' in row ? String(row.dosePerLiter) : row.quantity;
 return { ...row, amount, original: amount };
}));
const stockLocked = products.value.length > 0 && !plant.canConsume;
const showProducts = computed(() => !event.watering || fertilized.value);
const history = ref<Page<PlantRevision>>();
const saving = ref(false);
const loading = ref(false);
const error = ref('');
function fail(cause: unknown) {
 if (cause instanceof ApiError && [401, 403].includes(cause.status)) return emit('accessLost', cause);
 const key = cause instanceof ApiError && (Object.values(cause.fields).flat()[0] ?? cause.code);
 error.value = key && te(key) ? t(key) : t('auth.errors.requestFailed');
}
async function revisions(page: number) {
 if (loading.value) return;
 loading.value = true; error.value = '';
 try { history.value = await plantsApi.revisions(plant.id, event.id, page); }
 catch (cause) { fail(cause); }
 finally { loading.value = false; }
}
function summary(values: RevisionValues) {
 const water = values.watering;
 const rows = water ? water.with_products ? water.fertilizers : [] : values.substrates;
 return [
  values.occurred_at && formatDateTime(values.occurred_at, locale.value),
  values.maintenance && maintenanceLabel(values.maintenance.type, t),
  water && t(water.with_products ? 'plants.watering.with' : 'plants.watering.without'),
  water?.water_liters && `${water.water_liters} L`,
  ...((rows ?? []).map(row => `${row.name} · ${row.quantity} ${row.unit}${'dosePerLiter' in row ? ' (' + row.dosePerLiter + ' ' + row.unit + '/L)' : ''}`)),
  values.comment,
 ].filter(Boolean).join(' · ') || '—';
}
async function save() {
 if (!editable || saving.value || !reason.value.trim()) return;
 const input: PlantEventCorrection = { version: plant.version, reason: reason.value.trim() };
 if (removing.value) input.remove = true;
 else {
  if (occurredAt.value !== originalDate) {
   const date = instanceDate(occurredAt.value);
   if (!Number.isFinite(+date)) { error.value = t('plants.errors.timeInvalid'); return; }
   input.occurred_at = date.toISOString();
  }
  if (comment.value.trim() !== (event.comment ?? '')) input.comment = comment.value.trim() || null;
  if (event.maintenance && type.value !== event.maintenance.type) input.type = type.value;
  if (event.watering) {
   if (fertilized.value !== event.watering.withProducts) input.with_products = fertilized.value;
   if (Number(volume.value) !== Number(event.watering.waterLiters ?? 0)) input.water_liters = volume.value || null;
  }
  if (showProducts.value) {
   const changed = products.value.filter(row => Number(row.amount) !== Number(row.original));
   if (changed.length) input.amounts = changed.map(row => ({ movement_id: row.movementId, value: row.amount }));
  }
 }
 saving.value = true; error.value = '';
 try { await plantsApi.correct(plant.id, event.id, input); emit('saved', removing.value); }
 catch (cause) { fail(cause); }
 finally { saving.value = false; }
}
if (!editable) void revisions(1);
else if (event.maintenance) void plantsApi.maintenanceTypes().then(names => { customTypes.value = names; }).catch(fail);
</script>
<template>
 <FormDialog visible size="compact" :icon="editable ? 'edit' : 'journal'" :title="t(editable ? 'plants.correction.edit' : 'plants.correction.history')" :close-label="t('actions.close')" :busy="saving" :error="error" @update:visible="emit('close')">
  <form :id="id" class="dialog-form revision" @submit.prevent="save">
   <div class="revision-context">
    <PlantActionIdentity :plant="plant" />
    <span class="revision-action"><AppIcon :name="actionIcon" />{{ action }}</span>
    <time v-if="!editable || removing" :datetime="event.occurredAt">{{ formatDateTime(event.occurredAt, locale) }}</time>
   </div>
   <template v-if="editable">
    <template v-if="!removing">
     <div class="dialog-form-grid">
      <div class="field" :class="{ 'dialog-wide': !event.watering && !event.maintenance }">
       <label :for="id+'-date'">{{ t('plants.occurredAt') }}</label>
       <input :id="id+'-date'" v-model="occurredAt" type="datetime-local" required :max="instanceDateInput(new Date()).slice(0, 16)" :disabled="saving" />
      </div>
      <div v-if="event.watering" class="field">
       <label :for="id+'-volume'">{{ t('plants.fertilizers.volume') }}</label>
       <input :id="id+'-volume'" :value="volume" type="number" step="0.001" min="0.001" max="1000000" inputmode="decimal" :required="fertilized && products.length > 0" :disabled="saving || stockLocked" @input="volume = ($event.target as HTMLInputElement).value" />
      </div>
      <div v-if="event.maintenance" class="field">
       <label :id="id+'-type'">{{ t('plants.maintenance.type') }}</label>
       <NSelect v-model:value="type" :aria-labelledby="id+'-type'" :options="types" filterable tag :disabled="saving" />
      </div>
     </div>
     <AppSwitch v-if="event.watering" v-model="fertilized" :disabled="saving || stockLocked">{{ t('plants.watering.with') }}</AppSwitch>
     <div v-if="showProducts && products.length" class="dialog-form-grid">
      <div v-for="(row, index) in products" :key="row.movementId" class="field" :class="{ 'dialog-wide': products.length === 1 }">
       <label :for="id+'-amount-'+index">{{ row.name }} · {{ event.watering ? t('plants.fertilizers.dose', {unit: row.unit}) : row.unit }}</label>
       <input :id="id+'-amount-'+index" :value="row.amount" type="number" step="0.001" min="0.001" max="1000000" inputmode="decimal" required :disabled="saving || stockLocked" @input="row.amount = ($event.target as HTMLInputElement).value" />
      </div>
     </div>
     <small v-if="products.length">{{ t(stockLocked ? 'plants.correction.stockRights' : 'plants.correction.help') }}</small>
     <div class="field">
      <label :for="id+'-comment'">{{ t('plants.comment') }}</label>
      <textarea :id="id+'-comment'" v-model="comment" rows="3" maxlength="2000" :disabled="saving" />
     </div>
    </template>
    <p v-else role="alert">{{ t('plants.correction.confirmRemove') }}</p>
    <div class="field">
     <label :for="id+'-reason'">{{ t('plants.correction.reason') }}</label>
     <NInput v-model:value="reason" :input-props="{ id: id+'-reason', required: true }" :maxlength="500" placeholder="" :disabled="saving" />
    </div>
   </template>
   <NButton v-if="event.revision && !history" :loading="loading" :disabled="saving" @click="revisions(1)">
    <template #icon><AppIcon name="journal" /></template>{{ t('plants.correction.show') }}
   </NButton>
   <section v-if="history" class="changes">
    <strong v-if="editable">{{ t('plants.correction.history') }}</strong>
    <article v-for="change in history.data" :key="change.version">
     <small>{{ formatDateTime(change.recordedAt, locale) }} · {{ t('plants.correction.author') }} <abbr :title="change.actorId">#{{ change.actorId.slice(0,8) }}</abbr></small>
     <strong>{{ change.reason }}</strong>
     <div><b>{{ t('plants.correction.before') }}</b> {{ summary(change.previous) }}</div>
     <div><b>{{ t('plants.correction.after') }}</b> {{ summary(change.corrected) }}</div>
    </article>
    <CollectionPagination v-if="history.meta.last_page > 1" :page="history.meta.current_page" :last-page="history.meta.last_page" :total="history.meta.total" :disabled="loading || saving" :label="t('plants.correction.history')" @page="revisions" />
   </section>
  </form>
  <template v-if="editable" #footer>
   <div class="revision-actions" :class="{ removing }">
    <NButton v-if="!removing" class="remove" :aria-label="t('actions.delete')" :title="t('actions.delete')" type="error" secondary :disabled="saving" @click="removing = true; error = ''"><template #icon><AppIcon name="trash"/></template>{{ t('actions.delete') }}</NButton>
    <NButton class="cancel" :aria-label="t('actions.cancel')" :title="t('actions.cancel')" :disabled="saving" @click="removing ? removing = false : emit('close')"><template #icon><AppIcon name="close"/></template>{{ t('actions.cancel') }}</NButton>
    <NButton :type="removing ? 'error' : 'primary'" attr-type="submit" :form="id" :disabled="!reason.trim() || saving || loading" :loading="saving"><template #icon><AppIcon :name="removing ? 'trash' : 'save'"/></template>{{ t(removing ? 'plants.correction.remove' : 'plants.correction.save') }}</NButton>
   </div>
  </template>
 </FormDialog>
</template>
<style scoped>
.revision, .changes { display:grid; grid-template-columns: minmax(0, 1fr); gap:var(--ui-content-gap); overflow-wrap:anywhere; }
.revision-context { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2); }
.revision-context .plant-action-identity { display: flex; flex-wrap: wrap; align-items: baseline; gap: var(--space-1) var(--space-2); margin-right: auto; }
.revision-context :deep(.record-reference) { margin-top: 0; }
.revision-context time { flex-basis: 100%; color: var(--theme-muted); font-size: .78rem; }
.revision-action { display: inline-flex; align-items: center; gap: var(--ui-icon-gap); padding: var(--space-1) var(--space-2); background: var(--theme-subtle); border-radius: 1rem; font-size: .75rem; }
.revision-action svg { flex: none; width: 1rem; height: 1rem; }
.revision .field { grid-template-columns: minmax(0, 1fr); align-self: end; }
.revision input { min-width: 0; max-width: 100%; }
.revision textarea { field-sizing: content; min-height: calc(2lh + 1.125rem); max-height: calc(5lh + 1.125rem); }
.revision-actions { container-type: inline-size; display: flex; flex-wrap: wrap; align-items: center; justify-content: flex-end; gap: var(--space-2); width: 100%; }
.revision-actions .remove { margin-right: auto; }
.revision-actions :deep(.n-button__icon) { margin: 0; }
@container (max-width: 22rem) {
 .revision-actions .remove, .removing .cancel { width: 2.5rem; padding: 0; }
 .revision-actions .remove :deep(.n-button__content), .removing .cancel :deep(.n-button__content) { display: none; }
}
@container (max-width: 17.5rem) {
 .revision-actions .cancel { width: 2.5rem; padding: 0; }
 .revision-actions .cancel :deep(.n-button__content) { display: none; }
}
.changes article { display:grid; gap:var(--space-1); background:var(--theme-subtle); padding:var(--space-3); border-radius:.65rem; font-size:.8rem; }
</style>
