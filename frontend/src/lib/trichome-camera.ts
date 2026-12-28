import { computed, ref, shallowRef } from 'vue';

interface Range { min: number; max: number; step: number }
interface Point { x: number; y: number }
interface CameraCapabilities extends MediaTrackCapabilities {
 zoom?: Range;
 focusMode?: string[];
 focusDistance?: Range;
}
interface CameraSettings extends MediaTrackSettings {
 focusMode?: string;
 focusDistance?: number;
 pointsOfInterest?: Point[];
}

const digital = { min: 1, max: 6, step: 0.1 };

function usableRange(range?: Range) {
 if (!range || !Number.isFinite(range.min) || !Number.isFinite(range.max) || range.min >= range.max) return;
 return { min: range.min, max: range.max, step: range.step > 0 ? range.step : (range.max - range.min) / 100 };
}

export function useTrichomeCamera() {
 const track = shallowRef<MediaStreamTrack>();
 const deviceZoom = ref<Range>();
 const zoom = ref(1);
 const zoomRange = computed(() => deviceZoom.value ?? digital);
 const crop = computed(() => deviceZoom.value ? 1 : zoom.value);
 const distanceRange = ref<Range>();
 const distance = ref(0);
 const autoMode = ref<string>();
 const manual = ref(false);
 const tapEnabled = ref(false);
 const point = ref<Point>();
 const adjusting = ref(false);
 const focusError = ref(false);
 let pending = false;

 function reset() {
  track.value = undefined;
  deviceZoom.value = distanceRange.value = undefined;
  autoMode.value = undefined;
  point.value = undefined;
  zoom.value = 1;
  distance.value = 0;
  pending = adjusting.value = manual.value = tapEnabled.value = focusError.value = false;
 }

 function connect(source: MediaStreamTrack) {
  track.value = source;
  if (!source.getCapabilities || !source.applyConstraints) return;
  let capabilities: CameraCapabilities;
  let settings: CameraSettings;
  try {
   capabilities = source.getCapabilities();
   settings = source.getSettings();
  } catch {
   // Optional device controls must not prevent capture from a working stream.
   return;
  }
  const range = usableRange(capabilities.zoom);
  if (range && range.min > 0 && settings.zoom !== undefined && settings.zoom >= range.min && settings.zoom <= range.max) {
   deviceZoom.value = range;
   zoom.value = settings.zoom;
  }
  const modes = capabilities.focusMode ?? [];
  autoMode.value = ['continuous', 'single-shot'].find(mode => modes.includes(mode));
  if (modes.includes('manual')) {
   distanceRange.value = usableRange(capabilities.focusDistance);
   distance.value = settings.focusDistance ?? distanceRange.value?.min ?? 0;
   manual.value = settings.focusMode === 'manual';
  }
  const supported = navigator.mediaDevices.getSupportedConstraints?.() as { pointsOfInterest?: boolean } | undefined;
  tapEnabled.value = !!autoMode.value && !!(supported?.pointsOfInterest || settings.pointsOfInterest);
  if (autoMode.value && settings.focusMode !== autoMode.value) autofocus();
 }

 function useDigitalZoom(current: number) {
  deviceZoom.value = undefined;
  zoom.value = Math.min(digital.max, Math.max(digital.min, zoom.value / current));
 }

 // Serialize camera changes. A fast slider drag only needs its latest pending value.
 async function apply() {
  const source = track.value;
  if (!source) return;
  if (adjusting.value) { pending = true; return; }
  adjusting.value = true;
  try {
   do {
    pending = false;
    const constraints: CameraSettings = {};
    if (deviceZoom.value) constraints.zoom = zoom.value;
    if (manual.value && distanceRange.value) {
     constraints.focusMode = 'manual';
     constraints.focusDistance = distance.value;
    } else if (autoMode.value) {
     constraints.focusMode = autoMode.value;
     if (point.value) constraints.pointsOfInterest = [point.value];
    }
    try {
     await source.applyConstraints({ advanced: [constraints] });
     if (source !== track.value || pending) continue;
     const actual: CameraSettings = source.getSettings();
     // Browsers can silently ignore unsupported advanced constraints.
     if (deviceZoom.value && Math.abs((actual.zoom ?? 1) - zoom.value) > deviceZoom.value.step / 2) {
      useDigitalZoom(actual.zoom || 1);
     }
     focusError.value = !!constraints.focusMode && !!actual.focusMode && actual.focusMode !== constraints.focusMode;
     if (manual.value && distanceRange.value && actual.focusDistance !== undefined) {
      focusError.value ||= Math.abs(actual.focusDistance - distance.value) > distanceRange.value.step / 2;
     }
     if (focusError.value) point.value = undefined;
    } catch {
     if (source !== track.value || pending) continue;
     const current = source.getSettings().zoom || 1;
     if (deviceZoom.value && current !== zoom.value) {
      useDigitalZoom(current);
      pending = !!constraints.focusMode;
     } else {
      focusError.value = true;
      point.value = undefined;
     }
    }
   } while (source === track.value && pending);
  } finally {
   if (source === track.value) adjusting.value = false;
  }
 }

 function setZoom(value: number) {
  zoom.value = value;
  point.value = undefined;
  if (deviceZoom.value) void apply();
 }

 function autofocus(target?: Point) {
  manual.value = false;
  point.value = target;
  void apply();
 }

 function setDistance(value: number) {
  manual.value = true;
  point.value = undefined;
  distance.value = value;
  void apply();
 }

 function focusAt(event: MouseEvent) {
  const bounds = (event.currentTarget as HTMLElement).getBoundingClientRect();
  const x = event.detail ? (event.clientX - bounds.left) / bounds.width : 0.5;
  const y = event.detail ? (event.clientY - bounds.top) / bounds.height : 0.5;
  autofocus({ x: 0.5 + (x - 0.5) / crop.value, y: 0.5 + (y - 0.5) / crop.value });
 }

 return { connect, reset, zoom, zoomRange, crop, deviceZoom, setZoom, autoMode, manual, autofocus,
  distanceRange, distance, setDistance, tapEnabled, point, focusAt, adjusting, focusError };
}
