<script setup lang="ts">
import PlantLabel from '../../components/PlantLabel.vue';
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton as Button, NSelect as Select } from 'naive-ui';
import FormDialog from '../../components/FormDialog.vue';
import AppIcon from '../../components/AppIcon.vue';
import Message from '../../components/AppMessage.vue';
import { listOfflineFiles, fetchOfflineSites, refreshOfflineCopy } from '../../lib/offline-sites-access';
import { useOfflineSync } from '../../lib/offline-sync';
import { formatDateTime } from '../../lib/date-time';
import {
  clearOfflineDirectory, clearOfflineLibrary, readOfflineDrafts, updateOfflineDrafts,
  watchOfflineSitesChange, type OfflineDraft,
} from '../../lib/offline-sites.js';

const { t, locale } = useI18n();
const passphrase = ref('');
const working = ref(false);
const error = ref(false);
const reviewed = ref<OfflineDraft[] | null>(null);
const chooseFiles = ref(false);
const fileIds = ref<string[]>([]);
const fileOptions = ref<{ value: string; label: string }[]>([]);
const fileSearchLoading = ref(false);
const fileSearchError = ref(false);
let fileSearchTimer: ReturnType<typeof setTimeout>;
let fileSearchRequest: AbortController | undefined;

function searchFiles(search = '') {
  clearTimeout(fileSearchTimer);
  fileSearchRequest?.abort();
  const request = new AbortController();
  fileSearchRequest = request;
  fileSearchError.value = false;
  fileSearchLoading.value = true;
  fileSearchTimer = setTimeout(async () => {
    try {
      const files = await listOfflineFiles(search.trim().slice(0, 120), request.signal);
      if (request.signal.aborted) return;
      const options = new Map(fileOptions.value.filter(option => fileIds.value.includes(option.value)).map(option => [option.value, option]));
      for (const file of files) options.set(file.id, { value: file.id, label: file.title });
      fileOptions.value = [...options.values()];
    } catch {
      if (!request.signal.aborted) fileSearchError.value = true;
    } finally {
      if (!request.signal.aborted) fileSearchLoading.value = false;
    }
  }, search ? 250 : 0);
}

function updateFileSelection(value: string[] | null) {
  fileIds.value = value?.slice(0, 4) ?? [];
}

function editFiles() {
  chooseFiles.value = true;
  searchFiles();
}

function cancelFiles() {
  clearTimeout(fileSearchTimer);
  fileSearchRequest?.abort();
  chooseFiles.value = false;
  fileIds.value = [];
  fileOptions.value = [];
}

let reviewSecret = '';
let reviewGeneration = 0;

const sync = useOfflineSync();
const { active: autoSyncEnabled, metadata, savedFiles, pending: pendingCount, sentCount, sendError, stop: stopAutoSync } = sync;
const busy = computed(() => working.value || sync.running.value);

async function enableAutoSync() {
  const secret = passphrase.value;
  if (secret.length < 12 || busy.value) return;
  passphrase.value = '';
  await run(async () => {
    if (!await sync.enable(secret)) throw new Error('Offline copy unavailable');
  });
}

async function run(work?: () => Promise<void>) {
  if (working.value || (work && sync.running.value)) return;
  working.value = true;
  error.value = false;
  try { await work?.(); }
  catch { error.value = true; }
  finally {
    await sync.readPending();
    if (sync.storageError.value) error.value = true;
    working.value = false;
  }
}

async function save() {
  if (passphrase.value.length < 12) return;
  const secret = passphrase.value;
  passphrase.value = '';
  await run(async () => {
    await refreshOfflineCopy(secret, fileIds.value);
    cancelFiles();
  });
}

async function openDrafts(secret: string) {
  const journal = await readOfflineDrafts(secret);
  if (!journal) return null;
  const current = await fetchOfflineSites();
  if (current.accountId !== journal.accountId || current.deviceId !== journal.deviceId) throw new Error('Mobile registration changed');
  return journal;
}

function send() {
  const secret = passphrase.value;
  if (secret.length < 12 || busy.value) return;
  passphrase.value = '';
  return sync.send(secret);
}

function review() {
  const secret = passphrase.value;
  if (secret.length < 12 || busy.value) return;
  passphrase.value = '';
  return run(async () => {
    const generation = reviewGeneration;
    const journal = await openDrafts(secret);
    if (generation !== reviewGeneration || !journal) return;
    reviewed.value = journal.drafts;
    reviewSecret = secret;
  });
}

function closeReview() {
  reviewGeneration++;
  reviewSecret = '';
  reviewed.value = null;
}

function removeDraft(id: string) {
  return run(async () => {
    await updateOfflineDrafts([id], reviewSecret);
    reviewed.value = reviewed.value?.filter(note => note.operation_id !== id) ?? null;
    if (!reviewed.value?.length) closeReview();
  });
}

let unwatch = () => {};
onMounted(() => {
  unwatch = watchOfflineSitesChange(closeReview);
  document.addEventListener('visibilitychange', closeReview);
  void run();
});
onUnmounted(() => {
  unwatch();
  cancelFiles();
  document.removeEventListener('visibilitychange', closeReview);
  closeReview();
});
</script>

<template>
  <div class="offline-sites-settings">
    <div class="offline-status" role="status">
      <span v-if="metadata"><AppIcon name="clock" />{{ t('offlineSites.savedUntil', { date: formatDateTime(new Date(metadata.expiresAt), locale) }) }}</span>
      <span v-else-if="!busy && !error">{{ t('accountSecurity.offline.noCopy') }}</span>
      <span v-if="savedFiles"><AppIcon name="folder" />{{ t('offlineFiles.saved', { count: savedFiles }) }}</span>
      <span v-if="pendingCount"><AppIcon name="arrowUp" />{{ t('offlineJournal.pending', { count: pendingCount }) }}</span>
      <span v-if="autoSyncEnabled"><AppIcon name="refresh" />{{ t('offlineSites.autoActive') }}</span>
    </div>
    <p>{{ t('offlineSites.settingsHelp') }}</p>
    <p>{{ t('offlineSites.storageRisk') }}</p>
    <Message v-if="error" type="error" role="alert" closable>{{ t('offlineSites.saveError') }}</Message>
    <Message v-if="sentCount" type="success" role="status" closable>{{ t('offlineJournal.sent', { count: sentCount }) }}</Message>
    <Message v-if="sendError" type="warning" role="status" closable>{{ t('offlineJournal.sendError') }}</Message>
    <form class="dialog-form" @submit.prevent="save">
      <div class="field">
        <label for="offline-sites-passphrase">{{ t('offlineSites.passphrase') }}</label>
        <input id="offline-sites-passphrase" v-model="passphrase" type="password" autocomplete="new-password"
          minlength="12" maxlength="256" required :disabled="busy" aria-describedby="offline-sites-passphrase-help">
        <small id="offline-sites-passphrase-help">{{ t('offlineSites.passphraseHelp') }}</small>
      </div>
      <div v-if="chooseFiles" class="field">
        <label for="offline-files-picker">{{ t('offlineFiles.title') }}</label>
        <Select :value="fileIds" :options="fileOptions" :loading="fileSearchLoading" multiple remote filterable clearable
          :disabled="busy" :placeholder="t('offlineFiles.search')" :input-props="{ id: 'offline-files-picker' }"
          @search="searchFiles" @update:value="updateFileSelection" />
        <small>{{ t('offlineFiles.limit') }}</small>
        <Message v-if="fileSearchError" type="error">{{ t('offlineFiles.searchError') }}</Message>
      </div>
      <div class="offline-site-actions">
        <Button type="primary" attr-type="submit" :loading="busy" :disabled="passphrase.length < 12">
          <template #icon><AppIcon name="download" /></template>{{ t('offlineSites.save') }}
        </Button>
        <Button v-if="!chooseFiles" :disabled="busy" @click="editFiles">
          <template #icon><AppIcon name="folder" /></template>{{ t('offlineFiles.choose') }}
        </Button>
        <Button v-else :disabled="busy" @click="cancelFiles">{{ t('actions.cancel') }}</Button>
      </div>
      <div v-if="metadata || pendingCount || autoSyncEnabled" class="offline-site-actions">
        <h4>{{ t('accountSecurity.offline.sync') }}</h4>
        <Button v-if="autoSyncEnabled" @click="stopAutoSync">{{ t('offlineSites.autoStop') }}</Button>
        <Button v-else-if="metadata || pendingCount" :disabled="busy || passphrase.length < 12" @click="enableAutoSync">
          <template #icon><AppIcon name="refresh" /></template>{{ t('offlineSites.autoStart') }}
        </Button>
        <Button v-if="pendingCount" :disabled="busy || passphrase.length < 12" @click="send">
          <template #icon><AppIcon name="arrowUp" /></template>{{ t('offlineJournal.send') }}
        </Button>
        <Button v-if="pendingCount" :disabled="busy || passphrase.length < 12" @click="review">
          <template #icon><AppIcon name="edit" /></template>{{ t('offlineJournal.review') }}
        </Button>
      </div>
      <div v-if="metadata || savedFiles" class="offline-site-actions">
        <h4>{{ t('accountSecurity.offline.remove') }}</h4>
        <Button v-if="savedFiles" :disabled="busy" @click="run(async () => { await clearOfflineLibrary(); })">
          {{ t('offlineFiles.remove') }}
        </Button>
        <Button v-if="metadata" :disabled="busy" @click="run(() => clearOfflineDirectory())">
          <template #icon><AppIcon name="trash" /></template>{{ t('offlineSites.clear') }}
        </Button>
      </div>
    </form>
  </div>
  <FormDialog v-if="reviewed" :visible="true" :busy="busy" icon="edit" size="compact"
    :title="t('offlineJournal.review')" :close-label="t('actions.cancel')" @update:visible="!$event && closeReview()">
    <p>{{ t('offlineJournal.discardHelp') }}</p>
    <ul class="journal-drafts">
      <li v-for="draft in reviewed" :key="draft.operation_id">
        <template v-if="draft.kind === 'maintenance' || draft.kind === 'watering'">
          <PlantLabel :plant="{ id: draft.plant_id, name: draft.plant_name }" v-slot="{ title }"><strong>{{ title }} · {{ draft.kind === 'maintenance' ? draft.type : t(draft.fertilizers?.length ? 'offlinePlants.withFertilizer' : 'offlinePlants.watering') }}</strong></PlantLabel>
          <p v-if="draft.kind === 'watering' && draft.water_liters">{{ t('offlinePlants.volumeValue', { liters: draft.water_liters }) }}</p>
          <p v-if="draft.kind === 'watering' && draft.fertilizers?.length">{{ draft.fertilizers.map(product => product.name).join(', ') }}</p>
          <p v-if="draft.comment">{{ draft.comment }}</p>
          <p v-if="draft.attachment">{{ draft.attachment.name }}</p>
        </template>
        <template v-else-if="draft.kind === 'photo'">
          <PlantLabel :plant="{ id: draft.plant_id, name: draft.plant_name }" v-slot="{ title }"><strong>{{ title }} · {{ t('offlinePlants.photoFile') }}</strong></PlantLabel>
          <p>{{ draft.attachment.name }}</p>
        </template>
        <template v-else-if="draft.kind === 'creation'">
          <strong>{{ draft.name || draft.strain_name }} · {{ t('offlinePlants.planned') }}</strong>
          <p>{{ draft.strain_name }} · {{ draft.location_name }}</p>
        </template>
        <template v-else>
          <strong>{{ draft.title }}</strong>
          <p>{{ draft.body }}</p>
        </template>
        <p v-if="'occurred_at' in draft"><time :datetime="draft.occurred_at">{{ formatDateTime(draft.occurred_at, locale) }}</time></p>
        <Message v-if="draft.rejection" type="warning">{{ t(draft.rejection) }}</Message>
        <Button type="error" :disabled="busy" @click="removeDraft(draft.operation_id)">
          <template #icon><AppIcon name="trash" /></template>{{ t('offlineJournal.discard') }}
        </Button>
      </li>
    </ul>
  </FormDialog>
</template>

<style scoped>
.offline-sites-settings, .offline-sites-settings form { display: grid; gap: var(--ui-content-gap); min-width: 0; grid-template-columns: minmax(0, 1fr); }
.offline-sites-settings p, .offline-sites-settings h4 { flex-basis: 100%; margin: 0; font-size: .8rem; }
.offline-sites-settings p { color: var(--theme-muted); }
.offline-status { display: flex; flex-wrap: wrap; gap: var(--ui-grid-gap); padding: var(--space-3); background: var(--theme-subtle); border-radius: .7rem; }
.offline-status:empty { display: none; }
.offline-status span { display: flex; align-items: center; gap: var(--ui-icon-gap); font-size: .8rem; font-weight: 600; }
.offline-status svg { flex: none; }
.offline-site-actions + .offline-site-actions { border-top: 1px solid var(--theme-border); padding-top: var(--ui-content-gap); }
.offline-site-actions .n-button { height: auto; min-height: var(--app-control-height); max-width: 100%; white-space: normal; }
.offline-site-actions :deep(.n-button__content) { padding-block: var(--space-1); line-height: 1.4; }
.journal-drafts { display: grid; gap: var(--ui-content-gap); padding-inline-start: var(--space-5); overflow-wrap: anywhere; }
.journal-drafts p { white-space: pre-wrap; }
.offline-site-actions { display: flex; flex-wrap: wrap; gap: var(--space-2); }
</style>
