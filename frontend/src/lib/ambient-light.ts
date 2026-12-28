import { onBeforeUnmount, onMounted, ref } from 'vue';
import { ambientReading } from './light-meter';

interface AmbientSensor extends EventTarget {
 readonly illuminance: number | null;
 start(): void;
 stop(): void;
}
type SensorConstructor = new (options: { frequency: number }) => AmbientSensor;
type SensorIssue = 'insecure' | 'noSensor' | 'blocked' | 'unavailable';

export function useAmbientLight() {
 const Sensor = (window as Window & { AmbientLightSensor?: SensorConstructor }).AmbientLightSensor;
 const supported = window.isSecureContext && typeof Sensor === 'function';
 const issue = ref<SensorIssue | null>(!window.isSecureContext ? 'insecure' : !supported ? 'noSensor' : null);
 const lux = ref<number | null>(null);
 const listening = ref(false);
 let sensor: AmbientSensor | null = null;
 let timeout: number | undefined;

 function stop() {
  window.clearTimeout(timeout);
  const previous = sensor;
  sensor = null;
  listening.value = false;
  lux.value = null;
  previous?.stop();
 }

 function fail(error?: unknown) {
  const name = error instanceof DOMException ? error.name : '';
  issue.value = name === 'NotAllowedError' || name === 'SecurityError' ? 'blocked' : 'unavailable';
  stop();
 }

 function start() {
  if (!supported || !Sensor || sensor || document.hidden) return;
  issue.value = null;
  listening.value = true;
  try {
   const current = new Sensor({ frequency: 4 });
   sensor = current;
   current.addEventListener('reading', () => {
    if (sensor !== current) return;
    const value = ambientReading(current.illuminance);
    if (value === null) return fail();
    window.clearTimeout(timeout);
    lux.value = value;
   });
   current.addEventListener('error', event => {
    if (sensor === current) fail((event as Event & { error?: DOMException }).error);
   }, { once: true });
   // Browsers may expose the API even if no sensor is installed.
   timeout = window.setTimeout(() => { if (sensor === current) fail(); }, 3000);
   current.start();
  } catch (error) {
   fail(error);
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
 return { supported, listening, issue, lux, start, stop };
}
