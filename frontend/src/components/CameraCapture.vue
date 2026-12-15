<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton } from 'naive-ui';
import { registerModuleMessages } from '../lib/locale-messages';
import en from '../locales/en/trichome-camera.json';
import fr from '../locales/fr/trichome-camera.json';
import AppIcon from './AppIcon.vue';
import AppMessage from './AppMessage.vue';

const props = defineProps<{ autoStart?: boolean; disabled?: boolean; liveFrame?: { width: number; height: number; interval: number } }>();
const emit = defineEmits<{ frame: [image: ImageData, live: boolean, settings?: MediaTrackSettings]; streaming: [active: boolean]; error: [] }>();
const { t, mergeLocaleMessage } = useI18n();
registerModuleMessages(mergeLocaleMessage, { en: { trichomeCamera: en }, fr: { trichomeCamera: fr } });
const video = ref<HTMLVideoElement | null>(null);
const picker = ref<HTMLInputElement | null>(null);
const camera = ref<HTMLInputElement | null>(null);
const supported = typeof navigator.mediaDevices?.getUserMedia === 'function';
const starting = ref(false);
const live = ref(false);
const importing = ref(false);
const cameraError = ref(!supported);
const fileError = ref(false);
const canvas = document.createElement('canvas');
let stream: MediaStream | null = null;
let timer: number | undefined;
let generation = 0;

function pixels(source: HTMLVideoElement | HTMLImageElement, width: number, height: number) {
 const scale = Math.min(1, 1280 / Math.max(width, height));
 const w = props.liveFrame?.width ?? Math.max(1, Math.round(width * scale));
 const h = props.liveFrame?.height ?? Math.max(1, Math.round(height * scale));
 if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
 const context = canvas.getContext('2d', { willReadFrequently: true });
 if (!context) throw new Error('Canvas unavailable');
 if (props.liveFrame) {
  // Match the visible center crop so the overlay and the sampled pixels agree.
  const cropScale = Math.max(w / width, h / height);
  const sw = w / cropScale, sh = h / cropScale;
  context.drawImage(source, (width - sw) / 2, (height - sh) / 2, sw, sh, 0, 0, w, h);
 } else context.drawImage(source, 0, 0, w, h);
 const image = context.getImageData(0, 0, w, h);
 context.clearRect(0, 0, w, h);
 return image;
}

function stop() {
 // Permission may still be pending when the page is hidden or the user cancels.
 generation++;
 window.clearInterval(timer);
 stream?.getTracks().forEach(track => track.stop());
 stream = null;
 if (video.value) video.value.srcObject = null;
 starting.value = false;
 if (live.value) { live.value = false; emit('streaming', false); }
}

function failed() {
 stop();
 cameraError.value = true;
}

function sample(freeze = false) {
 const source = video.value;
 if (props.disabled || !live.value || !source || source.readyState < 2) return;
 try {
  const image = pixels(source, source.videoWidth, source.videoHeight);
  if (freeze) stop();
  emit('frame', image, !freeze, props.liveFrame ? stream?.getVideoTracks()[0]?.getSettings?.() : undefined);
 } catch { failed(); }
}

async function start() {
 if (!supported || starting.value || live.value || document.hidden) return;
 const current = ++generation;
 starting.value = true;
 cameraError.value = fileError.value = false;
 try {
  const media = await navigator.mediaDevices.getUserMedia({
   audio: false,
   video: {
    facingMode: { ideal: 'environment' },
    width: { ideal: props.liveFrame ? 640 : 1920 },
    height: { ideal: props.liveFrame ? 480 : 1080 },
   },
  });
  if (generation !== current || !video.value) { media.getTracks().forEach(track => track.stop()); return; }
  stream = media;
  for (const track of media.getVideoTracks()) {
   track.addEventListener('ended', () => { if (generation === current) failed(); }, { once: true });
  }
  video.value.srcObject = media;
  await video.value.play();
  if (generation !== current) return;
  starting.value = false;
  live.value = true;
  emit('streaming', true);
  timer = window.setInterval(() => sample(), props.liveFrame?.interval ?? 1000);
  sample();
 } catch { if (generation === current) failed(); }
}

async function supportedPhoto(file: File) {
 if (file.size < 12 || file.size > 10 * 1024 * 1024) return false;
 const header = new DataView(await file.slice(0, 12).arrayBuffer());
 switch (file.type) {
  case 'image/jpeg': return header.getUint16(0) === 0xffd8 && header.getUint8(2) === 0xff;
  case 'image/png': return header.getUint32(0) === 0x89504e47 && header.getUint32(4) === 0x0d0a1a0a;
  case 'image/webp': return header.getUint32(0) === 0x52494646 && header.getUint32(8) === 0x57454250;
  default: return false;
 }
}

async function importPhoto(event: Event) {
 const input = event.target as HTMLInputElement;
 const file = input.files?.[0];
 input.value = '';
 if (!file) return;
 stop();
 const current = generation;
 importing.value = true;
 fileError.value = false;
 let url = '';
 try {
  if (!await supportedPhoto(file)) throw new Error('Unsupported file');
  if (generation !== current) return;
  const image = new Image();
  url = URL.createObjectURL(file);
  await new Promise<void>((resolve, reject) => {
   image.onload = () => resolve();
   image.onerror = reject;
   image.src = url;
  });
  if (generation !== current) return;
  const { naturalWidth: width, naturalHeight: height } = image;
  if (!width || !height || width * height > 50_000_000) throw new Error('Unsupported resolution');
  cameraError.value = !supported;
  emit('frame', pixels(image, width, height), false);
 } catch {
  if (generation === current) { fileError.value = true; emit('error'); }
 } finally {
  if (url) URL.revokeObjectURL(url);
  importing.value = false;
 }
}

function onHide(event: Event) {
 if ((event.type === 'pagehide' || document.hidden) && (live.value || starting.value)) stop();
}
onMounted(() => {
 document.addEventListener('visibilitychange', onHide);
 window.addEventListener('pagehide', onHide);
 if (props.autoStart) void start();
});
onBeforeUnmount(() => {
 document.removeEventListener('visibilitychange', onHide);
 window.removeEventListener('pagehide', onHide);
 stop();
});
</script>

<template>
 <div class="camera-capture">
  <div v-show="live || starting" :class="{ 'camera-viewport': liveFrame }" :style="liveFrame && { aspectRatio: liveFrame.width + '/' + liveFrame.height }">
   <video ref="video" :aria-label="t('trichomeCamera.preview')" muted playsinline />
   <slot name="overlay" />
  </div>
  <div v-if="!liveFrame || supported" class="camera-controls">
   <NButton v-if="live && !liveFrame" type="primary" :disabled="disabled" @click="sample(true)">
    <template #icon><AppIcon name="camera" /></template>{{ t('trichomeCamera.freeze') }}
   </NButton>
   <NButton v-if="live || starting" @click="stop">
    <template #icon><AppIcon name="close" /></template>{{ t('trichomeCamera.stop') }}
   </NButton>
   <NButton v-else-if="supported" type="primary" :disabled="disabled || importing" @click="start">
    <template #icon><AppIcon name="camera" /></template>{{ t('trichomeCamera.start') }}
   </NButton>
   <template v-if="!liveFrame">
    <NButton v-if="cameraError" :disabled="disabled || importing" @click="camera?.click()">
     <template #icon><AppIcon name="camera" /></template>{{ t('trichomeCamera.take') }}
    </NButton>
    <NButton :disabled="disabled || importing" :loading="importing" @click="picker?.click()">
     <template #icon><AppIcon name="image" /></template>{{ t('trichomeCamera.import') }}
    </NButton>
    <input ref="picker" hidden type="file" accept="image/jpeg,image/png,image/webp" :aria-label="t('trichomeCamera.import')" @change="importPhoto" />
    <input ref="camera" hidden type="file" accept="image/*" capture="environment" :aria-label="t('trichomeCamera.take')" @change="importPhoto" />
   </template>
  </div>
  <span v-if="starting" role="status">{{ t('trichomeCamera.starting') }}</span>
  <AppMessage v-if="fileError" type="warning" role="alert">{{ t('trichomeCamera.fileError') }}</AppMessage>
  <AppMessage v-else-if="cameraError" type="warning" role="alert">{{ t(liveFrame ? 'trichomeCamera.liveError' : 'trichomeCamera.cameraError') }}</AppMessage>
 </div>
</template>

<style scoped>
.camera-viewport { position: relative; overflow: hidden; border-radius: .75rem; background: var(--theme-subtle); }
.camera-viewport video { position: absolute; inset: 0; height: 100%; max-height: none; object-fit: cover; }
.camera-capture { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--ui-content-gap); }
video { display: block; width: 100%; max-height: 45vh; border-radius: .65rem; background: var(--theme-subtle); }
.camera-controls { display: flex; flex-wrap: wrap; gap: var(--space-2); }
.camera-controls .n-button { min-height: var(--app-control-height); }
.camera-viewport + .camera-controls .n-button { flex: 1 1 auto; }
</style>
