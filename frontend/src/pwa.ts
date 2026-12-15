import { readonly, ref } from 'vue';

const available = ref(false);
const applying = ref(false);
const failed = ref(false);
let registration: ServiceWorkerRegistration | undefined;

export const pwaUpdate = {
  available: readonly(available),
  applying: readonly(applying),
  failed: readonly(failed),
  apply: applyUpdate,
};

function activate(worker: ServiceWorker) {
  return new Promise<void>((resolve, reject) => {
    const timeout = window.setTimeout(() => finish(false), 10_000);
    function finish(activated: boolean) {
      window.clearTimeout(timeout);
      worker.removeEventListener('statechange', onStateChange);
      if (activated) resolve();
      else reject(new Error('Service worker activation failed.'));
    }
    function onStateChange() {
      if (worker.state === 'activated') finish(true);
      else if (worker.state === 'redundant') finish(false);
    }
    worker.addEventListener('statechange', onStateChange);
    try {
      worker.postMessage({ type: 'canabicultarr.apply-update' });
      onStateChange();
    } catch { finish(false); }
  });
}

async function applyUpdate() {
  if (!registration || !available.value || applying.value) return;
  applying.value = true;
  failed.value = false;
  try {
    if (!navigator.onLine) throw new Error('Offline.');
    const worker = registration.waiting ?? registration.active;
    if (worker && worker.state !== 'activated') await activate(worker);
    window.location.reload();
  } catch {
    failed.value = true;
    applying.value = false;
  }
}

function monitorUpdate(reg: ServiceWorkerRegistration) {
  registration = reg;
  const reveal = () => { if (reg.active && reg.waiting) available.value = true; };
  const observeInstall = () => {
    const worker = reg.installing;
    if (!worker) return;
    const onStateChange = () => {
      if (worker.state === 'installed' || worker.state === 'redundant') {
        worker.removeEventListener('statechange', onStateChange);
        reveal();
      }
    };
    worker.addEventListener('statechange', onStateChange);
  };
  let checking = false;
  async function check() {
    if (checking || document.hidden || !navigator.onLine) return;
    checking = true;
    try { await reg.update(); } catch { /* Retry on the next foreground check. */ }
    finally { checking = false; reveal(); }
  }

  let controller = navigator.serviceWorker.controller;
  navigator.serviceWorker.addEventListener('controllerchange', () => {
    const next = navigator.serviceWorker.controller;
    if (controller && next && next !== controller) available.value = true;
    controller = next;
  });
  reg.addEventListener('updatefound', observeInstall);
  observeInstall();
  reveal();
  document.addEventListener('visibilitychange', check);
  window.addEventListener('online', check);
  window.setInterval(check, 5 * 60_000);
}

export function registerOfflineFallback(): void {
  if (!import.meta.env.PROD || !window.isSecureContext || !('serviceWorker' in navigator)) return;
  const register = () => {
    // Registration failure must not block online authentication or data access.
    void navigator.serviceWorker.register('/sw.js', { scope: '/', updateViaCache: 'none' }).then(monitorUpdate).catch(() => {});
  };
  if (document.readyState === 'complete') register();
  else window.addEventListener('load', register, { once: true });
}
