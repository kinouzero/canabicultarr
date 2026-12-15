import { computed, inject, onMounted, onUnmounted, readonly, ref, watch, type InjectionKey } from 'vue';
import { ApiError } from '../api/auth';
import { fetchOfflineSites, reconcileOfflineSites, refreshOfflineCopy, uploadOfflineDraft } from './offline-sites-access';
import { clearOfflineDirectory, clearOfflineSites, readOfflineDrafts, readOfflineState, updateOfflineDrafts, unlockOfflineSites, watchOfflineSitesChange, type OfflineSitesMetadata } from './offline-sites.js';
import { offlineDraftRejections } from './offline-draft-rejections';

export function createOfflineSync(accountId: () => string | undefined) {
  const active = ref(false);
  const running = ref(false);
  const online = ref(navigator.onLine);
  const metadata = ref<OfflineSitesMetadata | null>(null);
  const lastSyncAt = ref<string | null>(null);
  const savedFiles = ref(0);
  const pending = ref(0);
  const conflicts = ref(0);
  const rejectedCount = ref(0);
  const sentCount = ref(0);
  const sendError = ref(false);
  const storageError = ref(false);
  const failed = computed(() => sendError.value || rejectedCount.value > 0);
  const status = computed(() => {
    if (!online.value) return 'offline';
    if (running.value) return 'running';
    if (storageError.value) return 'unavailable';
    if (conflicts.value) return 'conflicts';
    if (failed.value) return 'failed';
    if (pending.value) return 'waiting';
    return lastSyncAt.value ? 'synced' : 'online';
  });
  let readGeneration = 0;
  let session: { secret: string; accountId: string; deviceId: string; expiresAt: number } | undefined;
  let request: AbortController | undefined;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let generation = 0;
  let unwatch = () => {};
  let reconciling: Promise<void> | undefined;

  function stop() {
    generation++;
    clearTimeout(timer);
    session = undefined;
    active.value = false;
    request?.abort();
  }

  function reset() {
    stop();
    readGeneration++;
    request = undefined;
    running.value = false;
    metadata.value = lastSyncAt.value = null;
    savedFiles.value = pending.value = sentCount.value = conflicts.value = rejectedCount.value = 0;
    sendError.value = storageError.value = false;
  }

  async function readPending() {
    const account = accountId();
    if (!account || !window.isSecureContext || typeof indexedDB === 'undefined') return;
    const attempt = ++readGeneration;
    const state = await readOfflineState().catch(() => null);
    if (attempt !== readGeneration || account !== accountId()) return;
    storageError.value = !state;
    const local = state?.metadata ?? state?.outbox ?? state?.lastSync;
    if (local && local.accountId !== account) {
      reset();
      return;
    }
    const scoped = <T extends { accountId: string; deviceId: string }>(record?: T | null) =>
      record?.accountId === account && record.deviceId === local?.deviceId ? record : null;
    const outbox = scoped(state?.outbox);
    const lastSync = scoped(state?.lastSync);
    metadata.value = scoped(state?.metadata);
    savedFiles.value = metadata.value ? scoped(state?.library)?.count ?? 0 : 0;
    lastSyncAt.value = lastSync && Number.isFinite(Date.parse(lastSync.at)) ? lastSync.at : null;
    if (pending.value && !outbox && !running.value) sendError.value = false;
    pending.value = outbox?.count ?? 0;
    conflicts.value = outbox?.conflictCount ?? 0;
    rejectedCount.value = outbox?.rejectedCount ?? 0;
    if (!running.value && session && (session.accountId !== local?.accountId || session.deviceId !== local?.deviceId)) stop();
  }

  async function enable(secret: string) {
    const account = accountId();
    if (!account || running.value || session) return false;
    const attempt = generation;
    await reconciling;
    const scope = await unlockOfflineSites(secret, false) ?? await readOfflineDrafts(secret);
    if (!scope || scope.accountId !== account || account !== accountId() || attempt !== generation || session || running.value) return false;
    const duration = 15 * 60_000;
    session = { secret, accountId: account, deviceId: scope.deviceId, expiresAt: Date.now() + duration };
    active.value = true;
    timer = setTimeout(stop, duration);
    void resume();
    return true;
  }

  async function send(secret: string, automatic?: NonNullable<typeof session>) {
    const account = accountId();
    if (!account || running.value) return;
    const operation = new AbortController();
    const signal = operation.signal;
    request = operation;
    running.value = true;
    sentCount.value = 0;
    sendError.value = false;

    async function synchronize() {
      if (signal.aborted) return;
      const state = await readOfflineState();
      const scope = state.metadata ?? state.outbox;
      if (signal.aborted) return;
      if (!scope || scope.accountId !== account || (automatic && scope.deviceId !== automatic.deviceId)) {
        if (automatic) stop();
        return;
      }
      const journal = await readOfflineDrafts(secret);
      if (signal.aborted || (!journal && !automatic)) return;

      let current;
      try {
        current = await fetchOfflineSites(signal);
      } catch (cause) {
        if (!signal.aborted && cause instanceof ApiError) {
          if ([401, 403].includes(cause.status)) {
            await clearOfflineSites(state.revision);
            if (!signal.aborted) stop();
          } else if (cause.status === 409) await clearOfflineDirectory(state.revision);
        }
        throw cause;
      }
      if (signal.aborted) return;
      if (current.accountId !== account || current.deviceId !== scope.deviceId
        || (journal && (journal.accountId !== account || journal.deviceId !== scope.deviceId))) {
        await clearOfflineSites(state.revision);
        if (!signal.aborted) stop();
        return;
      }
      if (state.metadata && state.metadata.version !== current.version) await clearOfflineDirectory(state.revision);
      const accepted: string[] = [];
      const rejected = new Map<string, string>();
      let refreshPlants = false;
      for (const draft of journal?.drafts ?? []) {
        if (signal.aborted) break;
        try {
          await uploadOfflineDraft(draft, scope, signal);
          accepted.push(draft.operation_id);
          if (draft.kind && draft.kind !== 'note') refreshPlants = true;
        } catch (cause) {
          if (signal.aborted) break;
          sendError.value = true;
          if (cause instanceof ApiError) {
            const reason = [cause.code, ...Object.values(cause.fields).flat()].find(code => Object.hasOwn(offlineDraftRejections, code));
            if (reason) rejected.set(draft.operation_id, offlineDraftRejections[reason]);
            else if (cause.status === 409) rejected.set(draft.operation_id, 'offlinePlants.otherConflict');
          }
          if (!(cause instanceof ApiError) || ![403, 404, 409, 422].includes(cause.status)) break;
        }
      }
      if (signal.aborted) return;
      if (accepted.length || rejected.size) {
        await updateOfflineDrafts(accepted, secret, rejected, signal, {
          accountId: account, deviceId: scope.deviceId, at: sendError.value ? null : current.savedAt,
        });
      }
      if (signal.aborted) return;
      sentCount.value = accepted.length;
      if (state.metadata && (refreshPlants || automatic)) {
        try {
          await refreshOfflineCopy(secret, [], signal, current);
        } catch (cause) {
          if (!signal.aborted && cause instanceof ApiError && [401, 403, 409].includes(cause.status)) {
            await reconcileOfflineSites(scope.accountId);
          }
          throw cause;
        }
      }
    }

    try {
      // Read the queue after acquiring the origin-wide lock so a waiting tab sees prior receipts.
      if (navigator.locks) await navigator.locks.request('canabicultarr-offline-sync', { signal }, synchronize);
      else await synchronize();
    } catch {
      if (!signal.aborted) sendError.value = true;
    } finally {
      if (operation === request) {
        running.value = false;
        request = undefined;
        await readPending();
      }
    }
  }

  function updateConnection() {
    online.value = navigator.onLine;
  }

  async function resume() {
    updateConnection();
    if (session && session.expiresAt <= Date.now()) stop();
    const account = accountId();
    if (!account || running.value || !navigator.onLine || document.visibilityState !== 'visible') return;
    if (session) await send(session.secret, session);
    else {
      reconciling ??= reconcileOfflineSites(account).finally(() => { reconciling = undefined; });
      await reconciling;
      await readPending();
    }
  }

  watch(accountId, () => { reset(); void readPending(); }, { flush: 'sync' });
  onMounted(() => {
    window.addEventListener('online', resume);
    window.addEventListener('offline', updateConnection);
    if (!window.isSecureContext || typeof indexedDB === 'undefined') return;
    unwatch = watchOfflineSitesChange(() => void readPending());
    window.addEventListener('pageshow', resume);
    document.addEventListener('visibilitychange', resume);
  });
  onUnmounted(() => {
    reset();
    unwatch();
    window.removeEventListener('online', resume);
    window.removeEventListener('offline', updateConnection);
    window.removeEventListener('pageshow', resume);
    document.removeEventListener('visibilitychange', resume);
  });
  return { active: readonly(active), running: readonly(running), pending: readonly(pending), sentCount: readonly(sentCount),
    online: readonly(online), conflicts: readonly(conflicts), lastSyncAt: readonly(lastSyncAt),
    metadata: readonly(metadata), savedFiles: readonly(savedFiles), storageError: readonly(storageError),
    status, sendError: failed, readPending, reset, enable, stop, send, resume };
}

export const offlineSyncKey: InjectionKey<ReturnType<typeof createOfflineSync>> = Symbol('offlineSync');

export function useOfflineSync() {
  const sync = inject(offlineSyncKey);
  if (!sync) throw new Error('Offline sync is unavailable outside the application');
  return sync;
}
