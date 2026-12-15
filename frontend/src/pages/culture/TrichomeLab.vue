<script setup lang="ts">
import { computed, defineAsyncComponent, inject, onBeforeUnmount, ref, shallowRef } from 'vue';
import { NButton, NCard } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import type { ApiError } from '../../api/auth';
import { plantTitle } from '../../lib/plant-title';
import { plantsApi, type Plant } from '../../api/plants';
import type { ReferenceOption } from '../../api/sensors';
import AppIcon from '../../components/AppIcon.vue';
import PageTitle from '../../components/PageTitle.vue';
import ReferenceSelect from '../../components/ReferenceSelect.vue';
import CameraCapture from '../../components/CameraCapture.vue';
import TrichomeResult from '../../components/TrichomeResult.vue';
import { insightPreferenceScope } from '../../lib/insight-preferences';
import { registerModuleMessages } from '../../lib/locale-messages';
import type { TrichomeAnalysis } from '../../lib/trichome-analysis';
import en from '../../locales/en/trichomes.json';
import fr from '../../locales/fr/trichomes.json';

const TrichomeHistory = defineAsyncComponent(() => import('../../components/TrichomeHistory.vue'));
const props = defineProps<{ plant?: Pick<Plant, 'id' | 'name'> }>();
const emit = defineEmits<{ accessLost: [cause: ApiError] }>();
const { t, mergeLocaleMessage } = useI18n();
registerModuleMessages(mergeLocaleMessage, { en: { trichomes: en }, fr: { trichomes: fr } });
const account = inject(insightPreferenceScope);
const choosing = ref(false);
const selected = ref<ReferenceOption | null>(null);
const target = computed(() => props.plant ?? selected.value);
const result = shallowRef<{ image: string; analysis: TrichomeAnalysis }>();
const live = ref(false);
const pending = ref(false);
const failed = ref(false);
const saving = ref(false);
let sequence = 0;
let image = '';
let worker: Worker | undefined;

async function listPlants(search: string, page: number) {
 const result = await plantsApi.list(search, page, 'all');
 return { ...result, data: result.data.map(plant => ({ id: plant.id, name: plantTitle(plant), detail: '#' + plant.id.slice(0, 8) })) };
}

function clear() {
 sequence++;
 pending.value = false;
 failed.value = false;
 result.value = undefined;
 image = '';
}
function streaming(active: boolean) {
 clear();
 live.value = active;
}
function analysisFailed() {
 clear();
 failed.value = true;
 worker?.terminate();
 worker = undefined;
}
function startWorker() {
 try {
  worker = new Worker(new URL('../../lib/trichome-worker.ts', import.meta.url), { type: 'module' });
  worker.onerror = analysisFailed;
  worker.onmessage = ({ data }) => {
   if (data.sequence !== sequence) return;
   pending.value = false;
   result.value = { image, analysis: data.analysis };
  };
 } catch { analysisFailed(); }
}
// Load the worker while connected. No further requests are needed to analyze frames.
startWorker();
onBeforeUnmount(() => { worker?.terminate(); });
function analyze(pixels: ImageData, preview: boolean) {
 if (preview && (pending.value || failed.value)) return;
 if (!preview) clear();
 if (!worker) startWorker();
 if (!worker) return;
 try {
  if (!preview) {
   const canvas = document.createElement('canvas');
   canvas.width = pixels.width;
   canvas.height = pixels.height;
   const context = canvas.getContext('2d');
   if (!context) throw new Error('Canvas unavailable');
   context.putImageData(pixels, 0, 0);
   image = canvas.toDataURL('image/jpeg', 0.9);
  }
  pending.value = true;
  worker.postMessage({ image: pixels, sequence: ++sequence }, [pixels.data.buffer]);
 } catch { analysisFailed(); }
}
</script>

<template>
 <NCard :bordered="false" :content-style="plant ? { padding: 0 } : undefined">
  <template v-if="!plant" #header><PageTitle icon="microscope">{{ t('workspaces.tabs.trichomes') }}</PageTitle></template>
  <div class="lab">
   <p>{{ t('trichomes.guide') }}</p>
   <div class="capture" :class="{ streaming: live }">
    <CameraCapture :auto-start="!plant" :disabled="saving || (pending && !live)" @streaming="streaming" @frame="analyze" @error="clear" />
    <p v-if="failed" role="alert">{{ t('trichomes.failed') }}</p>
    <p v-else-if="pending && !result" role="status">{{ t('trichomes.analyzing') }}</p>
    <TrichomeResult v-if="result" v-bind="result" :live="live" />
   </div>
   <p class="note">{{ t('trichomes.limit') }}</p>
   <div v-if="!plant" class="link-controls">
    <NButton v-if="!choosing" @click="choosing = true"><template #icon><AppIcon name="leaf" /></template>{{ t('trichomes.link') }}</NButton>
    <template v-else>
     <ReferenceSelect id="trichome-plant" :label="t('trichomes.plant')" :placeholder="t('trichomes.none')"
      :model-value="selected?.id ?? ''" :fetch-page="listPlants" :disabled="saving" @option="selected = $event" @access-lost="emit('accessLost', $event)" />
     <NButton :disabled="saving" @click="selected = null; choosing = false">{{ t(selected ? 'trichomes.unlink' : 'actions.cancel') }}</NButton>
    </template>
    <span v-if="!selected" class="note">{{ t('trichomes.temporary') }}</span>
   </div>
   <TrichomeHistory v-if="target && account && account !== 'anonymous'" :key="account + ':' + target.id" :account-id="account"
    :plant="target" :snapshot="!live && result?.image ? result : undefined" @busy="saving = $event" @saved="clear" />
   <div v-if="result?.image"><NButton :disabled="saving" @click="clear">{{ t('trichomes.clear') }}</NButton></div>
  </div>
 </NCard>
</template>

<style scoped>
.lab { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--ui-content-gap); max-width: 62rem; margin-inline: auto; }
.capture { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--ui-content-gap); }
.capture.streaming { grid-template-columns: repeat(auto-fit, minmax(min(100%, 20rem), 1fr)); align-items: center; }
.lab p { margin: 0; }
.note { font-size: .85rem; color: var(--theme-muted); }
.link-controls { display: flex; flex-wrap: wrap; align-items: end; gap: var(--ui-content-gap); }
.link-controls .note { align-self: center; }
.link-controls .reference-select { flex: 1 1 18rem; }
</style>
