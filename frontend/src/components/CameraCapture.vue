<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue';
import { useTrichomeCamera } from '../lib/trichome-camera';
import { useI18n } from 'vue-i18n';
import { NButton } from 'naive-ui';
import { registerModuleMessages } from '../lib/locale-messages';
import en from '../locales/en/trichome-camera.json';
import fr from '../locales/fr/trichome-camera.json';
import AppIcon from './AppIcon.vue';
import AppMessage from './AppMessage.vue';

const props = defineProps<{ autoStart?: boolean; disabled?: boolean; liveFrame?: { width: number; height: number; interval: number } }>();
const emit = defineEmits<{ frame: [image: ImageData, live: boolean, settings?: MediaTrackSettings]; streaming: [active: boolean]; error: [] }>();
const { t, locale, mergeLocaleMessage } = useI18n();
registerModuleMessages(mergeLocaleMessage, { en: { trichomeCamera: en }, fr: { trichomeCamera: fr } });
const { connect, reset, zoom, zoomRange, crop, deviceZoom, setZoom, autoMode, manual, autofocus,
 distanceRange, distance, setDistance, tapEnabled, point, focusAt, adjusting, focusError } = useTrichomeCamera();
const video = ref<HTMLVideoElement | null>(null);
const aspect = ref(1);
function updateAspect() {
 if (video.value?.videoHeight) aspect.value = video.value.videoWidth / video.value.videoHeight;
}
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
 // Sample the same center crop as the preview, without upscaling small details.
 const magnification = source === video.value && !props.liveFrame ? crop.value : 1;
 const scale = Math.min(1 / magnification, 1280 / Math.max(width, height));
 const w = props.liveFrame?.width ?? Math.max(1, Math.round(width * scale));
 const h = props.liveFrame?.height ?? Math.max(1, Math.round(height * scale));
 if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
 const context = canvas.getContext('2d', { willReadFrequently: true });
 if (!context) throw new Error('Canvas unavailable');
 const cropScale = Math.max(w / width, h / height);
 const sw = props.liveFrame ? w / cropScale : width / magnification;
 const sh = props.liveFrame ? h / cropScale : height / magnification;
 context.drawImage(source, (width - sw) / 2, (height - sh) / 2, sw, sh, 0, 0, w, h);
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
 reset();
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
 if (props.disabled || adjusting.value || !live.value || !source || source.readyState < 2) return;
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
  if (!props.liveFrame) {
   updateAspect();
   const track = media.getVideoTracks()[0];
   if (track) connect(track);
  }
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
  <div v-show="live || starting" :class="liveFrame ? 'camera-viewport' : 'macro-viewport'"
   :style="liveFrame ? { aspectRatio: liveFrame.width + '/' + liveFrame.height } : { maxWidth: 45 * aspect + 'vh' }">
   <video ref="video" :aria-label="t('trichomeCamera.preview')" muted playsinline @resize="updateAspect"
    :style="crop > 1 ? { transform: 'scale(' + crop + ')' } : undefined" />
   <button v-if="live && tapEnabled" type="button" class="focus-target" :disabled="disabled"
    :aria-label="t('trichomeCamera.tap')" @click="focusAt">
    <span v-if="point" :style="{ left: (0.5 + (point.x - 0.5) * crop) * 100 + '%', top: (0.5 + (point.y - 0.5) * crop) * 100 + '%' }" />
   </button>
   <slot name="overlay" />
  </div>
  <div v-if="live && !liveFrame" class="lens-controls">
   <label>
    <span>{{ t(deviceZoom ? 'trichomeCamera.zoom' : 'trichomeCamera.digitalZoom') }}</span>
    <strong aria-hidden="true">{{ zoom.toLocaleString(locale, { maximumFractionDigits: 2 }) }}×</strong>
    <input type="range" v-bind="zoomRange" :disabled="disabled" :value="zoom" @input="setZoom(($event.target as HTMLInputElement).valueAsNumber)" />
   </label>
   <div v-if="autoMode || distanceRange" class="focus-controls">
    <label v-if="distanceRange">
     {{ t('trichomeCamera.manual') }}
     <input type="range" v-bind="distanceRange" :disabled="disabled" :value="distance" @input="setDistance(($event.target as HTMLInputElement).valueAsNumber)" />
    </label>
    <NButton v-if="autoMode" :disabled="disabled" :aria-pressed="!manual && !focusError" @click="autofocus()">
     {{ t('trichomeCamera.auto') }}
    </NButton>
   </div>
   <small v-if="focusError || (!autoMode && !distanceRange)" role="status">{{ t('trichomeCamera.nativeFocus') }}</small>
   <small v-else-if="tapEnabled">{{ t('trichomeCamera.tap') }}</small>
  </div>
  <div v-if="!liveFrame || supported" class="camera-controls">
   <NButton v-if="live && !liveFrame" type="primary" :disabled="disabled || adjusting" @click="sample(true)">
    <template #icon><AppIcon name="camera" /></template>{{ t('trichomeCamera.freeze') }}
   </NButton>
   <NButton v-if="live || starting" @click="stop">
    <template #icon><AppIcon name="close" /></template>{{ t('trichomeCamera.stop') }}
   </NButton>
   <NButton v-else-if="supported" type="primary" :disabled="disabled || importing" @click="start">
    <template #icon><AppIcon name="camera" /></template>{{ t('trichomeCamera.start') }}
   </NButton>
   <template v-if="!liveFrame">
    <NButton v-if="cameraError || live" :disabled="disabled || importing" @click="stop(); camera?.click()">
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
.macro-viewport { position: relative; overflow: hidden; width: 100%; justify-self: center; border-radius: .75rem; }
.focus-target { position: absolute; inset: 0; width: 100%; height: 100%; border: 0; background: transparent; cursor: crosshair; }
.focus-target:focus-visible { outline-offset: -3px; }
.focus-target span { position: absolute; width: 2.5rem; height: 2.5rem; border: 2px solid white; box-shadow: 0 0 2px 1px black; border-radius: .5rem; transform: translate(-50%, -50%); pointer-events: none; }
.lens-controls { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-2); font-size: .85rem; }
.lens-controls label { display: grid; grid-template-columns: 1fr auto; align-items: center; min-width: 0; flex: 1; }
.lens-controls input[type="range"] { grid-column: 1 / -1; width: 100%; min-width: 0; height: var(--app-control-height); margin: 0; accent-color: var(--app-accent); }
.lens-controls small { color: var(--theme-muted); }
.focus-controls { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2); }
.focus-controls label { flex-basis: 9rem; }
.camera-viewport { position: relative; overflow: hidden; border-radius: .75rem; background: var(--theme-subtle); }
.camera-viewport video { position: absolute; inset: 0; height: 100%; max-height: none; object-fit: cover; }
.camera-capture { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--ui-content-gap); }
video { display: block; width: 100%; max-height: 45vh; border-radius: .65rem; background: var(--theme-subtle); }
.camera-controls { display: flex; flex-wrap: wrap; gap: var(--space-2); }
.camera-controls .n-button { min-height: var(--app-control-height); }
.camera-viewport + .camera-controls .n-button { flex: 1 1 auto; }
</style>
