<script setup lang="ts">
import { computed, onUnmounted, ref, useId, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton } from 'naive-ui';
import { recordUrl, type QrRecord } from '../lib/record-link';
import { qrSvg, qrImage, printQrSheets, sheetFormats, type SheetLabel } from '../lib/qr-label';
import AppIcon from './AppIcon.vue';
import FormDialog from './FormDialog.vue';
import ListActionButton from './ListActionButton.vue';

const props = defineProps<{ records: QrRecord[] }>();
const emit = defineEmits<{ close: [] }>();
const { t } = useI18n();
const id = useId();
const selected = ref(0);
const format = computed(() => sheetFormats[selected.value]!);
const capacity = computed(() => format.value.columns * format.value.rows);
const page = ref(1);
const pages = computed(() => Math.ceil(props.records.length / capacity.value));
const busy = ref(false);
const failed = ref(false);
let disposed = false;
let cleanup: (() => void) | undefined;

watch(selected, () => { page.value = 1; failed.value = false; });
onUnmounted(() => { disposed = true; cleanup?.(); });

function labelsForPage(page: number): SheetLabel[] {
 const offset = (page - 1) * capacity.value;
 return props.records.slice(offset, offset + capacity.value).map(record => ({
  id: record.id, name: record.name,
  source: qrImage(qrSvg(recordUrl(record, window.location.origin))),
 }));
}
const preview = computed(() => {
 try { return labelsForPage(page.value); }
 catch { return null; }
});
async function print() {
 if (busy.value || !preview.value) return;
 busy.value = true; failed.value = false;
 try {
  cleanup?.();
  const labels = [];
  for (let i = 1; i <= pages.value; i++) {
   if (disposed) return;
   labels.push(...(i === page.value ? preview.value : labelsForPage(i)));
   if (i < pages.value) await new Promise(resolve => setTimeout(resolve, 0));
  }
  cleanup = await printQrSheets(t('qr.sheetTitle'), format.value, labels);
  if (disposed) cleanup();
 } catch { failed.value = true; }
 finally { busy.value = false; }
}
</script>

<template>
 <FormDialog :visible="true" size="standard" icon="qrcode" :title="t('qr.sheetTitle')" :close-label="t('actions.close')"
  :busy="busy" :error="failed || !preview ? t('qr.sheetError') : ''" @update:visible="!$event && emit('close')">
  <div class="sheet-layout">
   <div class="sheet-options">
    <label :for="id">{{ t('qr.sheetFormat') }}</label>
    <select :id="id" v-model="selected" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty'), searchable: false }" :disabled="busy">
     <option v-for="(size, index) in sheetFormats" :key="index" :value="index">{{ t('qr.sheetSize', { paper: size.paper, count: size.rows * size.columns, rows: size.rows, columns: size.columns }) }}</option>
    </select>
    <strong>{{ t('qr.sheetCount', { count: records.length }, records.length) }}</strong>
    <nav v-if="pages > 1" :aria-label="t('qr.sheetTitle')">
     <ListActionButton icon="arrowLeft" :label="t('qr.previousSheet')" :disabled="busy || page === 1" @click="page--" />
     <span role="status">{{ page }} / {{ pages }}</span>
     <ListActionButton icon="arrow" :label="t('qr.nextSheet')" :disabled="busy || page === pages" @click="page++" />
    </nav>
    <p>{{ t('qr.sheetHelp') }}</p>
    <small>{{ t('qr.addressHelp') }}</small>
   </div>
   <div v-if="preview" class="sheet-preview">
    <div class="sheet-page" :style="{ aspectRatio: format.width / format.height, gridTemplateColumns: 'repeat(' + format.columns + ', minmax(0,1fr))', gridTemplateRows: 'repeat(' + format.rows + ', minmax(0,1fr))', '--label-size': format.columns === 3 ? '1.52cqw' : '2cqw' }">
     <div v-for="label in preview" :key="label.id" class="sheet-label">
      <img :src="label.source" :alt="t('qr.image', { name: label.name })" />
      <div><strong>{{ label.name }}</strong><code>#{{ label.id.slice(0, 8) }}</code></div>
     </div>
    </div>
   </div>
  </div>
  <template #footer>
   <NButton type="primary" :disabled="!preview || busy" :loading="busy" @click="print"><template #icon><AppIcon name="printer" /></template>{{ t('qr.print') }}</NButton>
  </template>
 </FormDialog>
</template>

<style scoped>
.sheet-layout { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 16rem), 1fr)); gap: var(--ui-content-gap); }
.sheet-options { display: grid; grid-template-columns: minmax(0, 1fr); align-content: start; gap: var(--ui-control-gap); }
.sheet-options p, .sheet-options small { margin: 0; color: var(--theme-muted); }
.sheet-options strong { margin-top: var(--space-2); }
.sheet-preview { width: min(100%, 22rem); margin-inline: auto; container-type: inline-size; }
.sheet-page { display: grid; box-sizing: border-box; padding: 4.75%; border: 1px solid var(--theme-border); background: white; color: black; }
.sheet-label { display: flex; align-items: center; gap: .5cqw; padding: .7cqw; outline: 1px dashed #aaa; overflow: hidden; font: var(--label-size)/1.2 sans-serif; }
.sheet-label img { flex: none; width: auto; height: 100%; aspect-ratio: 1; }
.sheet-label strong { display: -webkit-box; -webkit-box-orient: vertical; -webkit-line-clamp: 4; overflow: hidden; overflow-wrap: anywhere; }
.sheet-label code { display: block; margin-top: .5cqw; font-size: .86em; }
.sheet-options nav { display: flex; align-items: center; gap: var(--ui-control-gap); }
</style>
