<script setup lang="ts">
import { computed, onMounted, ref, shallowRef, useId, watch } from 'vue';
import { NButton, NInput } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import type { Plant } from '../api/plants';
import { formatDateTime } from '../lib/date-time';
import { hasTrichomeHistory, MAX_OBSERVATIONS, openTrichomeHistory, type TrichomeObservation } from '../lib/trichome-history';
import InsightChart from './InsightChart.vue';
import AppIcon from './AppIcon.vue';
import TrichomeResult from './TrichomeResult.vue';

const props = defineProps<{
 accountId: string;
 plant: Pick<Plant, 'id' | 'name'>;
 snapshot?: Pick<TrichomeObservation, 'image' | 'analysis'>;
}>();
const emit = defineEmits<{ busy: [value: boolean]; saved: [] }>();
const { t, locale } = useI18n();
const id = useId();
const busy = ref(false);
const exists = ref<boolean>();
const error = ref('');
const passphrase = ref('');
const confirmation = ref('');
const history = shallowRef<Awaited<ReturnType<typeof openTrichomeHistory>>>();
const entries = shallowRef<TrichomeObservation[]>([]);
const selected = ref('');
const saved = ref(false);
const removing = ref(false);
const current = computed(() => entries.value.find(row => row.id === selected.value));
const full = computed(() => entries.value.length >= MAX_OBSERVATIONS);
const matches = computed(() => passphrase.value.length >= 12 && (exists.value || confirmation.value === passphrase.value));
const date = (row: TrichomeObservation) => formatDateTime(row.savedAt, locale.value);

const trend = computed(() => {
 const rows = [...entries.value].reverse();
 const series = ['clear', 'milky', 'amber', 'unknown'].map(kind => ({
  label: t('trichomes.kind.' + kind),
  values: rows.map(({ analysis: { heads } }) => {
   if (!heads.length) return null;
   return Math.round(1000 * heads.filter(head => head.kind === kind).length / heads.length) / 10;
  }),
 }));
 return { labels: rows.map((row, i) => (i + 1) + ' · ' + date(row)), series };
});
watch(() => props.snapshot, value => {
 if (value) saved.value = false;
 removing.value = false;
 if (!exists.value) passphrase.value = confirmation.value = '';
});
function lock() {
 saved.value = false;
 history.value = undefined;
 entries.value = [];
 passphrase.value = confirmation.value = selected.value = '';
 removing.value = false;
 error.value = '';
}
async function checkHistory() {
 if (!window.isSecureContext || !crypto.subtle || typeof indexedDB === 'undefined') {
  error.value = 'unavailable';
  return;
 }
 try { exists.value = await hasTrichomeHistory(props.accountId, props.plant.id); }
 catch { error.value = 'storage'; }
}
onMounted(checkHistory);

async function run(action: 'unlock' | 'save' | 'remove') {
 if (busy.value || !props.plant.id || exists.value === undefined) return;
 const snapshot = props.snapshot;
 if (action === 'save' && (!snapshot || full.value)) return;
 if (action === 'remove' && (!current.value || !removing.value)) return;
 if (!history.value && !matches.value) return;
 busy.value = true;
 emit('busy', true);
 error.value = '';
 try {
  if (!history.value) {
   history.value = await openTrichomeHistory(props.accountId, props.plant.id, passphrase.value);
   passphrase.value = confirmation.value = '';
   entries.value = history.value.entries;
   selected.value = entries.value[0]?.id ?? '';
  }
  if (action === 'save' && snapshot) {
   entries.value = await history.value.save(snapshot.image, snapshot.analysis);
   selected.value = entries.value[0].id;
   saved.value = true;
   emit('saved');
  } else if (action === 'remove') {
   entries.value = await history.value.remove(selected.value);
   saved.value = false;
   selected.value = entries.value[0]?.id ?? '';
  }
  exists.value = entries.value.length > 0;
  if (!exists.value) lock();
 } catch (cause) {
  if (cause instanceof DOMException && cause.name === 'InvalidStateError') {
   lock();
   await checkHistory();
   error.value = 'changed';
  } else {
   error.value = cause instanceof DOMException && cause.name === 'OperationError' ? 'wrongKey' : 'storage';
  }
 } finally {
  busy.value = false;
  removing.value = false;
  emit('busy', false);
 }
}
</script>

<template>
 <section class="history" :aria-labelledby="id">
  <h3 :id="id"><AppIcon name="clock" />{{ t('trichomes.history', { name: plant.name }) }}</h3>
  <span v-if="error" role="alert">{{ t('trichomes.' + error) }}</span>
  <p v-if="exists === false && !snapshot">{{ t('trichomes.empty') }}</p>
  <form v-else-if="exists !== undefined && !history" @submit.prevent="run(exists ? 'unlock' : 'save')">
   <p>{{ t(exists ? 'trichomes.unlockHelp' : 'trichomes.encryptHelp') }}</p>
   <div class="field">
    <label :for="id + '-pass'">{{ t('trichomes.passphrase') }}</label>
    <NInput type="password" v-model:value="passphrase" :input-props="{ id: id + '-pass', autocomplete: 'off' }" :disabled="busy" :maxlength="256" placeholder="" />
   </div>
   <div v-if="!exists" class="field">
    <label :for="id + '-confirm'">{{ t('trichomes.confirm') }}</label>
    <NInput type="password" v-model:value="confirmation" :input-props="{ id: id + '-confirm', autocomplete: 'off' }" :disabled="busy" :maxlength="256" placeholder="" />
    <small v-if="confirmation && confirmation !== passphrase">{{ t('trichomes.mismatch') }}</small>
   </div>
   <NButton type="primary" attr-type="submit" :loading="busy" :disabled="!matches || busy">{{ t(exists ? 'trichomes.unlock' : 'trichomes.save') }}</NButton>
  </form>
  <template v-if="history">
   <div class="controls">
    <NButton v-if="snapshot" type="primary" :disabled="busy || full" @click="run('save')">
     <template #icon><AppIcon name="save" /></template>{{ t('trichomes.save') }}
    </NButton>
    <span v-if="saved" role="status">{{ t('trichomes.saved') }}</span>
    <NButton :disabled="busy" @click="lock">{{ t('trichomes.lock') }}</NButton>
   </div>
   <p v-if="full">{{ t('trichomes.full', { max: MAX_OBSERVATIONS }) }}</p>
   <InsightChart v-if="entries.length > 1" v-bind="trend" unit="%" :label="t('trichomes.trend')" />
   <div v-if="current" class="field">
    <label :for="id + '-compare'">{{ t('trichomes.compare') }}</label>
    <select :id="id + '-compare'" v-model="selected" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }" :disabled="busy" @change="removing = false">
     <option v-for="(row, index) in entries" :key="row.id" :value="row.id">
      {{ entries.length - index }} · {{ date(row) }} · {{ t('trichomes.stage.' + (row.analysis.stage ?? 'unknown')) }}
     </option>
    </select>
   </div>
   <template v-if="current">
    <TrichomeResult :key="current.id" :analysis="current.analysis" :image="current.image" />
    <div class="controls">
     <template v-if="removing">
      <span>{{ t('trichomes.confirmRemove', { date: date(current) }) }}</span>
      <NButton :disabled="busy" @click="removing = false">{{ t('actions.cancel') }}</NButton>
      <NButton type="error" :loading="busy" @click="run('remove')">{{ t('trichomes.removeNow') }}</NButton>
     </template>
     <NButton v-else :disabled="busy" @click="removing = true">{{ t('trichomes.remove') }}</NButton>
    </div>
   </template>
  </template>
 </section>
</template>

<style scoped>
.history, form { display: grid; gap: var(--ui-content-gap); grid-template-columns: minmax(0, 1fr); }
.history { border-top: 1px solid var(--theme-border); padding-top: var(--ui-content-gap); }
h3, p { margin: 0; overflow-wrap: anywhere; }
h3 { font-size: 1rem; }
h3 svg { vertical-align: middle; margin-right: var(--space-2); }
p { font-size: .85rem; color: var(--theme-muted); }
form { max-width: 32rem; }
form .n-button { justify-self: start; }
.controls { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2); }
.field { min-width: 0; }
select { width: 100%; max-width: 100%; }
</style>
