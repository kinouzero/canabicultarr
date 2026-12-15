<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import type { LocationQueryRaw } from 'vue-router';
import { apiRequest } from '../api/auth';
import type { Page } from '../api/types';
import { preferenceStore, setUiPreference } from '../lib/ui-preferences';
import type { AppPanel, Workspace } from '../navigation';
import AppIcon from './AppIcon.vue';
import DetailDialog from './DetailDialog.vue';
import PageSkeleton from './PageSkeleton.vue';

interface Destination {
  id: AppPanel;
  label: string;
  section: string;
  icon: string;
  query?: LocationQueryRaw;
}
const props = defineProps<{ account: string; active: AppPanel; workspaces: Workspace[]; disabled: boolean }>();
const emit = defineEmits<{ opened: []; select: [panel: AppPanel, focus: boolean, query?: LocationQueryRaw] }>();
const { t } = useI18n();
const open = ref(false);
const input = ref<HTMLInputElement>();
const results = ref<HTMLElement>();
const search = ref('');
const pending = ref(false);
const partial = ref(false);
const records = ref<Destination[]>([]);
const pages = computed<Destination[]>(() => [
  { id: 'home', label: t('dashboard.manage'), section: '', icon: 'home' },
  ...props.workspaces.flatMap(workspace => workspace.panels.map(item => ({
    id: item.id, label: t(item.label), section: t(workspace.label), icon: item.icon,
  }))),
]);
const preference = 'layout:quick-access';
const maximum = 3;
const shortcutHint = /Mac/.test(navigator.platform) ? '⌘ K' : 'Ctrl K';
const shortcuts = computed(() => {
  const saved = preferenceStore(props.account).values[preference];
  const ids = Array.isArray(saved) ? saved : ['home', 'plants', 'measurements'];
  return [...new Set(ids)].flatMap(id => pages.value.filter(page => page.id === id)).slice(0, maximum);
});
const pinned = (id: AppPanel) => shortcuts.value.some(item => item.id === id);
function toggle(id: AppPanel) {
  const ids = shortcuts.value.map(page => page.id);
  if (!pinned(id) && ids.length === maximum) return;
  setUiPreference(props.account, preference, pinned(id) ? ids.filter(item => item !== id) : [...ids, id]);
}
function normalize(value: string) {
  return value.normalize('NFD').replace(/\p{M}/gu, '').toLowerCase();
}
const term = computed(() => search.value.trim());
const matches = computed(() => {
  const text = normalize(term.value);
  const items = pages.value.filter(page => normalize(page.label + ' ' + page.section).includes(text));
  return term.value ? [...records.value, ...items] : [...shortcuts.value, ...items.filter(page => !pinned(page.id))];
});
const sources = [
  { id: 'plants', endpoint: 'plants', key: 'plant' },
  { id: 'catalog', endpoint: 'strains', key: 'strain' },
  { id: 'assets', endpoint: 'assets', key: 'asset' },
] as const;
watch([open, term, pages], ([visible, value], _, cleanup) => {
  records.value = [];
  partial.value = false;
  pending.value = visible && value.length >= 2;
  if (!pending.value) return;
  const controller = new AbortController();
  const { signal } = controller;
  let disposed = false;
  const timer = window.setTimeout(async () => {
    const timeout = window.setTimeout(() => controller.abort(), 8000);
    const requests = sources.flatMap(({ id, endpoint, key }) => {
      const page = pages.value.find(item => item.id === id);
      if (!page) return [];
      const params = new URLSearchParams({ search: value, per_page: '4' });
      if (id !== 'assets') params.set('status', 'all');
      return [apiRequest<Page<{ id: string; name: string }>>(`${endpoint}?${params}`, undefined, { raw: true, signal })
        .then(response => response.data.map(item => ({
          ...page, section: page.label, label: item.name, query: { [key]: item.id },
        })))];
    });
    const responses = await Promise.allSettled(requests);
    window.clearTimeout(timeout);
    if (disposed) return;
    records.value = responses.flatMap(response => response.status === 'fulfilled' ? response.value : []);
    partial.value = responses.some(response => response.status === 'rejected');
    pending.value = false;
  }, 250);
  cleanup(() => { disposed = true; window.clearTimeout(timer); controller.abort(); });
});
async function show(event?: MouseEvent) {
  if (event?.currentTarget instanceof HTMLButtonElement) event.currentTarget.focus({ preventScroll: true });
  emit('opened');
  search.value = '';
  open.value = true;
  await nextTick();
  input.value?.focus();
}
function select(item: Destination) {
  open.value = false;
  emit('select', item.id, true, item.query);
}
function move(offset: number) {
  const options = [...(results.value?.querySelectorAll<HTMLButtonElement>('.quick-result') ?? [])];
  const current = options.findIndex(item => item === document.activeElement);
  (options[current + offset] ?? input.value)?.focus();
}
function shortcut(event: KeyboardEvent) {
  if (props.disabled || event.defaultPrevented || event.isComposing || event.altKey || !(event.metaKey || event.ctrlKey) || event.key.toLowerCase() !== 'k') return;
  if (!open.value && document.querySelector('[aria-modal="true"]')) return;
  event.preventDefault();
  if (event.repeat) return;
  if (open.value) open.value = false;
  else void show();
}
onMounted(() => document.addEventListener('keydown', shortcut));
onUnmounted(() => document.removeEventListener('keydown', shortcut));
</script>

<template>
  <button class="quick-launch" type="button" aria-keyshortcuts="Control+k Meta+k" :disabled="disabled" @click="show">
    <AppIcon name="search" />{{ t('quickAccess.title') }}<kbd aria-hidden="true">{{ shortcutHint }}</kbd>
  </button>
  <Teleport to="body">
    <nav class="quick-bar" :aria-label="t('quickAccess.shortcuts')">
      <button v-for="page in shortcuts" :key="page.id" type="button" :disabled="disabled" :title="page.label" :aria-current="page.id === active ? 'page' : undefined" @click="select(page)">
        <AppIcon :name="page.icon" /><span>{{ page.id === 'home' ? t('quickAccess.home') : page.label }}</span>
      </button>
      <button type="button" :disabled="disabled" @click="show"><AppIcon name="search" /><span>{{ t('quickAccess.title') }}</span></button>
    </nav>
  </Teleport>
  <DetailDialog v-if="open" :title="t('quickAccess.title')" :close-label="t('quickAccess.close')" icon="search" size="compact" @close="open = false">
    <div class="quick-search" @keydown.down.prevent="move(1)" @keydown.up.prevent="move(-1)">
      <input ref="input" v-model="search" type="search" maxlength="120" autocomplete="off" :aria-label="t('quickAccess.placeholder')" :placeholder="t('quickAccess.placeholder')" @keydown.enter.prevent="!$event.isComposing && !pending && matches[0] && select(matches[0])" />
      <small v-if="!term">{{ t('quickAccess.help', { count: shortcuts.length, max: maximum }) }}</small>
      <PageSkeleton v-if="pending" compact />
      <small v-else-if="partial" role="status">{{ t('quickAccess.partial') }}</small>
      <small v-else-if="!matches.length" role="status">{{ t('quickAccess.empty') }}</small>
      <div ref="results" class="quick-results">
        <div v-for="item in matches" :key="item.id + JSON.stringify(item.query)" class="quick-row">
          <button type="button" class="quick-result" @click="select(item)">
            <AppIcon :name="item.icon" /><span>{{ item.label }}</span><small>{{ item.section }}</small>
          </button>
          <button v-if="!item.query" type="button" class="quick-pin" :aria-pressed="pinned(item.id)" :disabled="!pinned(item.id) && shortcuts.length >= maximum" :aria-label="t('quickAccess.pin', { page: item.label })" :title="t(!pinned(item.id) && shortcuts.length >= maximum ? 'quickAccess.full' : 'quickAccess.pin', { page: item.label })" @click="toggle(item.id)">
            <AppIcon :name="pinned(item.id) ? 'starFilled' : 'star'" />
          </button>
        </div>
      </div>
    </div>
  </DetailDialog>
</template>

<style scoped>
button { display: flex; align-items: center; gap: var(--space-2); background: transparent; color: var(--theme-text); border: 0; border-radius: .65rem; cursor: pointer; font: inherit; }
button:disabled { opacity: .4; cursor: default; }
button:focus-visible { outline: 2px solid var(--theme-focus); outline-offset: -2px; }
button:enabled:hover, button[aria-current] { background: var(--theme-subtle); color: var(--theme-focus); }
button svg { flex: none; width: 1.1rem; height: 1.1rem; }
.quick-launch { margin: var(--space-3) var(--space-3) 0; padding: 0 var(--space-3); min-height: 2.5rem; border: 1px solid var(--theme-border); font-size: .86rem; }
kbd { font: inherit; font-size: .72rem; color: var(--theme-muted); margin-left: auto; }
.quick-bar { display: none; }
.quick-search { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-2); }
.quick-search input { width: 100%; font-size: 1rem; }
.quick-results { overflow-y: auto; overscroll-behavior: contain; max-height: min(45dvh, 24rem); }
.quick-row { display: flex; gap: var(--space-1); }
.quick-result { flex: 1; min-width: 0; padding: var(--space-2); min-height: 2.75rem; text-align: left; }
.quick-result span { overflow-wrap: anywhere; }
small { color: var(--theme-muted); font-size: .78rem; }
.quick-result small { margin-left: auto; text-align: right; }
.quick-pin { flex: none; width: 2.75rem; justify-content: center; color: var(--theme-muted); }
.quick-pin[aria-pressed="true"] { color: var(--theme-focus); }
@media (max-width: 700px) {
  .quick-launch { display: none; }
  .quick-bar { position: fixed; z-index: 30; inset: auto 0 0; display: flex; padding: .3rem max(.4rem, env(safe-area-inset-right)) calc(.3rem + env(safe-area-inset-bottom)) max(.4rem, env(safe-area-inset-left)); background: var(--theme-surface); border-top: 1px solid var(--theme-border); }
  .quick-bar button { flex: 1; min-width: 0; flex-direction: column; justify-content: center; height: 3.2rem; gap: .22rem; font-size: .7rem; }
  .quick-bar span { max-width: 100%; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  :global(body:has(input:focus, textarea:focus, [contenteditable=true]:focus) .quick-bar) { display: none; }
}
</style>
