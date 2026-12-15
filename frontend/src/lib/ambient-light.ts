import { onBeforeUnmount, onMounted, ref } from 'vue';
import { ambientReading, type LightReading } from './light-meter';

interface AmbientSensor extends EventTarget {
 readonly illuminance: number | null;
 start(): void;
 stop(): void;
}
type SensorConstructor = new (options: { frequency: number }) => AmbientSensor;

export function useAmbientLight(onReading: (reading: LightReading | null) => void) {
 const Sensor = (window as Window & { AmbientLightSensor?: SensorConstructor }).AmbientLightSensor;
 const supported = typeof Sensor === 'function';
 const selected = ref(supported);
 const listening = ref(false);
 const unavailable = ref(false);
 let sensor: AmbientSensor | null = null;
 let timeout: number | undefined;

 function stop() {
  window.clearTimeout(timeout);
  const previous = sensor;
  sensor = null;
  listening.value = false;
  previous?.stop();
  onReading(null);
 }

 function useCamera() {
  stop();
  selected.value = false;
 }

 function start() {
  if (!Sensor || sensor || document.hidden) return;
  selected.value = listening.value = true;
  unavailable.value = false;
  onReading(null);
  try {
   const current = new Sensor({ frequency: 4 });
   sensor = current;
   const fallback = () => {
    if (sensor !== current) return;
    unavailable.value = true;
    useCamera();
   };
   current.addEventListener('reading', () => {
    if (sensor !== current) return;
    const value = ambientReading(current.illuminance);
    if (!value) return fallback();
    window.clearTimeout(timeout);
    onReading(value);
   });
   current.addEventListener('error', fallback, { once: true });
   // Some browsers expose the constructor even when the device has no sensor.
   timeout = window.setTimeout(fallback, 3000);
   current.start();
  } catch {
   unavailable.value = true;
   useCamera();
  }
 }

 function onHide(event: Event) {
  if (sensor && (document.hidden || event.type === 'pagehide')) stop();
 }
 onMounted(() => {
  document.addEventListener('visibilitychange', onHide);
  window.addEventListener('pagehide', onHide);
  start();
 });
 onBeforeUnmount(() => {
  document.removeEventListener('visibilitychange', onHide);
  window.removeEventListener('pagehide', onHide);
  if (sensor) stop();
 });
 return { supported, selected, listening, unavailable, start, stop, useCamera };
}
