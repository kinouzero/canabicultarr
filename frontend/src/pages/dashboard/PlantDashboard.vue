<script setup lang="ts">
import { useRowSelection } from '../../lib/row-selection';
import DashboardOptions from './DashboardOptions.vue';
import DashboardViews from './DashboardViews.vue';
import { useDashboardFilters, useDashboardLayout } from '../../lib/dashboard-preferences';
import { pwaUpdate } from '../../pwa';
import { useOfflineSync } from '../../lib/offline-sync';
import { locationIcons } from '../../lib/location';
import CollectionPagination from '../../components/CollectionPagination.vue';
import DisclosureSummary from '../../components/DisclosureSummary.vue';
import { registerModuleMessages } from '../../lib/locale-messages';
import PlantBatchActions from '../../components/PlantBatchActions.vue';
import { useReferenceOptions } from '../../lib/reference-options';
import { useDisclosureState } from '../../lib/disclosure-preferences';
import PageTitle from '../../components/PageTitle.vue';
import { useRoute } from 'vue-router';
import { queryString } from '../../lib/route-query';
import { useDashboardPlantDialogs } from '../../lib/dashboard-plant-dialogs';
import { phaseKeys as plantPhases, phaseLabel } from '../../lib/lifecycle';
import LocationReadings from '../../components/LocationReadings.vue';
import PlantPhotoCard from '../../components/PlantPhotoCard.vue';
import PlantPhaseIcon from '../../components/PlantPhaseIcon.vue';
import { formatDateTime } from '../../lib/date-time';
import { defineAsyncComponent, computed, watch, nextTick, onMounted, onUnmounted, reactive, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton as Button } from 'naive-ui';
import Message from '../../components/AppMessage.vue';
import AppIcon from '../../components/AppIcon.vue';
import ListActionButton from '../../components/ListActionButton.vue';
import type { LocationContext } from '../../api/types';
import { ApiError } from '../../api/auth';
import { locationsApi } from '../../api/locations';
import { plantDashboardApi, dashboardSorts, type DashboardFilters, type PlantDashboardPage, type PlantListScope, type Plant } from '../../api/plants';
import en from '../../locales/en/plant-home.json';
import fr from '../../locales/fr/plant-home.json';
import plantEn from '../../locales/en/plants.json';
import plantFr from '../../locales/fr/plants.json';
const metricIcons = { plants: 'leaf', planned: 'clock', due: 'bell', strains: 'strain' } as const;
const galleryLimit = 10;
const metricFilterLabels = { plants: 'showActive', planned: 'showPlanned', due: 'showDue' } as const;
const metricSelection = computed(() => ({ plants: !filters.dueOnly && criteria.value.status === 'active', planned: !filters.dueOnly && filters.status === 'planned', due: filters.dueOnly }));
function selectMetric(key: keyof typeof metricIcons) {
 if (key === 'due') toggleDue();
 else if (key === 'plants' || key === 'planned') showStatus(key === 'plants' ? 'active' : 'planned');
}

const PlantLifecycleDialog = defineAsyncComponent(() => import('../../components/PlantLifecycleDialog.vue'));
const PlantChannelDialog = defineAsyncComponent(() => import('../../components/PlantChannelDialog.vue'));
const channelTarget = ref<Pick<Plant, 'id' | 'name'> | null>(null);
const PlantWateringDialog = defineAsyncComponent(() => import('../../components/PlantWateringDialog.vue'));
const props = defineProps<{ initialSiteId: string | null; canManage: boolean }>();
const emit = defineEmits<{ siteChanged: [id: string | null]; browsePlants: [scope: PlantListScope]; accessLost: [cause: ApiError] }>();
const { t, te, locale, mergeLocaleMessage } = useI18n({ useScope: 'global' });
registerModuleMessages(mergeLocaleMessage, { en: { plantHome: en, plants: plantEn }, fr: { plantHome: fr, plants: plantFr } });
const PlantRegistry = defineAsyncComponent(() => import('../culture/PlantRegistry.vue'));
const CulturePlanning = defineAsyncComponent(() => import('../culture/CulturePlanning.vue'));
const planning = ref<InstanceType<typeof CulturePlanning> | null>(null);
const planningSelectionHeader = ref<HTMLElement | null>(null);
const mode = ref<'cards' | 'planning'>('cards');
const planningMode = computed(() => mode.value === 'planning');
const creatingPlant = ref(false);
const creationLocation = ref<LocationContext | null>(null);
const creationNotice = ref(0);
function createPlant() {
 if (!props.canManage || !site.value) return;
 creationLocation.value = { type: 'site', id: site.value.id, site: { ...site.value }, room: null, zone: null };
 creationNotice.value = 0; creatingPlant.value = true;
}
function closeCreation() {
 creatingPlant.value = false;
 void nextTick(() => document.querySelector<HTMLButtonElement>('.dashboard-create')?.focus());
}
function plantCreated(plant: Plant, count: number) {
 if (!planningMode.value) Object.assign(filters, { status: plant.phase === 'planned' ? 'planned' : 'active', phase: '', strainId: '', dueOnly: false });
 creationNotice.value = count;
 void load();
}
const { selected: batchSelection, select, selectMany, selectedIds: batchIds } = useRowSelection();
const manualPicks = new Set<string>();
function toggleBatch(id: string, checked: boolean) {
 if (checked) manualPicks.add(id);
 else manualPicks.delete(id);
 select(id, checked);
}
const batchOpen = ref(false);
const roomPage = ref(1);
const zonePages = ref<Record<string, number>>({});
let pageScope = '';
function changeRoomPage(page: number) { roomPage.value = page; void load(); }
function changeZonePage(id: string, page: number) { zonePages.value[id] = page; void load(); }
const previewRows = ref<Record<string, PlantDashboardPage['data']>>({});
const previewStates = reactive<Record<string, 'loading' | 'ready' | 'error'>>({});
const previewBusy = computed(() => Object.values(previewStates).some(state => state !== 'ready'));
let dashboardController: AbortController | null = null;
const data = ref<PlantDashboardPage | null>(null); const site = ref<{ id: string; name: string } | null>(null);
const loading = ref(false); const error = ref(''); const noSites = ref(false); const loadingSites = ref(false); const updatedAt = ref<string | null>(null);
const route = useRoute();
const {
 selectedPlantId, selectedPlantAction, openPlant, closePlant, restorePlantFocus,
 waterTarget, lifecycleTarget, actionSaved, dialogOpen,
} = useDashboardPlantDialogs(loading, load);
const { layout, visible: sections } = useDashboardLayout();
const showLocations = computed(() => sections.value.includes('locations'));
const showChannels = computed(() => showLocations.value && layout.channels);
const { filters, querySite, collectionQuery, rememberFilters, resetFilters, linked } = useDashboardFilters(props.initialSiteId, mode, loadScope);
const siteCatalog = useReferenceOptions({
 value: () => site.value?.id ?? querySite.value,
 selected: () => site.value ? { ...site.value, detail: '' } : null,
 disabled: () => loadingSites.value,
 fetchPage: () => sitePage, unavailable: () => t('selectControl.unavailable'),
 onError: cause => { if (cause instanceof ApiError && [401, 403].includes(cause.status)) failure(cause); },
});
const siteOptions = siteCatalog.options;
const backgroundFailed = ref(false);
const refreshFailed = computed(() => backgroundFailed.value || error.value || siteCatalog.failed.value);
async function sitePage(search: string, page: number) {
 const result = await locationsApi.list('sites', search, page);
 // Ancestor sites remain navigable when access is limited to a room or zone.
 return { ...result, data: result.data.map(row => ({ id: row.id, name: row.name, detail: '' })) };
}
let sequence = 0; let interval: ReturnType<typeof setInterval> | undefined;
const disclosurePreferences = useDisclosureState('dashboard');
const channelDisclosures = useDisclosureState('dashboard-channels');
const channelsExpanded = computed(() => channelDisclosures.isOpen('default', true));
const hasLocationChannels = computed(() => Object.values(data.value?.locationReadings ?? {}).some(readings => readings.length > 0));
function toggleAllChannels() {
 const expanded = !channelsExpanded.value;
 for (const key of Object.keys(channelDisclosures.states.value)) channelDisclosures.set(key, expanded);
 channelDisclosures.set('default', expanded);
}
const disclosures = computed<Record<string, boolean>>(() => {
 const result: Record<string, boolean> = {};
 groups.value.forEach((room, roomIndex) => {
  const key = disclosureKey('room', room.id);
  result[key] = disclosurePreferences.isOpen(key, roomIndex === 0);
  room.zones.forEach((zone, zoneIndex) => { const zoneKey = disclosureKey('zone', zone.key); result[zoneKey] = disclosurePreferences.isOpen(zoneKey, zoneIndex === 0); });
 });
 return result;
});
const strainOptions = ref<{ id: string; name: string }[]>([]);
const criteria = computed<DashboardFilters>(() => ({
 ...filters,
 status: filters.phase === 'maturation' && filters.status === 'active' ? 'all' : filters.status,
}));
const hasFilters = computed(() => !!filters.phase || !!filters.strainId || filters.dueOnly);
const hiddenFilters = computed(() =>
 (!sections.value.includes('filters') && (hasFilters.value || filters.sort !== 'name_asc'))
 || (!sections.value.includes('summary') && (filters.status === 'planned' || filters.dueOnly)));

function showStatus(status: 'active' | 'planned') {
 if (criteria.value.status === status && !filters.dueOnly) return;
 Object.assign(filters, { status, phase: '', dueOnly: false });
 rememberFilters();
}
function toggleDue() {
 if (loading.value) return;
 if (criteria.value.status !== 'active') { filters.status = 'active'; filters.phase = ''; }
 filters.dueOnly = !filters.dueOnly;
 rememberFilters();
}
const groups = computed(() => {
 const result = new Map<string, { name: string; zones: Map<string, { name: string; key: string; total: number; location: PlantListScope['location']; plants: PlantDashboardPage['data'] }> }>();
 for (const [key, header] of Object.entries(data.value?.groups ?? {})) {
  const location = header.location;
  // Headers remain available without fetching the gallery's cards.
  const roomId = location.room ? location.room.id : 'site';
  if (!result.has(roomId)) result.set(roomId, { name: location.room?.name ?? t('plantHome.siteLevel'), zones: new Map() });
  const room = result.get(roomId)!; const zoneId = location.zone?.id ?? 'room';
  room.zones.set(zoneId, { name: location.zone?.name ?? (location.room ? t('plantHome.roomLevel') : ''), key, total: header.total, location, plants: previewRows.value[key]?.slice(0, galleryLimit) ?? [] });
 }
 const isUnassigned = (zone: { id: string }) => zone.id === 'room' || zone.id === 'site';
 const rooms = [...result.entries()].map(([id, room]) => {
  const zones = [...room.zones.entries()]
   .map(([zoneId, zone]) => ({ id: zoneId, ...zone }))
   .filter(zone => zone.id !== 'room' || zone.total > 0)
   .sort((a, b) => Number(isUnassigned(a)) - Number(isUnassigned(b)) || a.name.localeCompare(b.name, locale.value));
  return { id, name: room.name, pagination: data.value?.rooms?.[id], zones, hasZones: zones.some(zone => !isUnassigned(zone)) };
 });
 return rooms.sort((a, b) => Number(a.id === 'site') - Number(b.id === 'site')
  || Number(b.hasZones) - Number(a.hasZones) || a.name.localeCompare(b.name, locale.value));
});
function disclosureKey(kind: 'room' | 'zone', id: string) { return `${site.value?.id}:${kind}:${id}`; }
function rememberDisclosure(key: string, event: Event) {
 const element = event.currentTarget as HTMLDetailsElement;
 if (element.isConnected && event.target === element && disclosures.value[key] !== element.open) disclosurePreferences.set(key, element.open);
}
function visibleGroups() {
 if (!showLocations.value) return [];
 return groups.value.flatMap(room => disclosures.value[disclosureKey('room', room.id)]
  ? room.zones.filter(zone => zone.id === 'room' || disclosures.value[disclosureKey('zone', zone.key)]).map(zone => zone.key) : []);
}
const previewBatchSize = 25;
function readMetadata(id: string, snapshot: DashboardFilters, signal: AbortSignal) {
 return plantDashboardApi.read(id, snapshot, { metadataOnly: true, roomPage: roomPage.value, zonePages: zonePages.value, signal });
}
function applyMetadata(result: PlantDashboardPage) {
 backgroundFailed.value = false;
 error.value = '';
 data.value = result;
 roomPage.value = result.room_meta?.current_page ?? 1;
 strainOptions.value = result.filterOptions?.strains ?? [];
 updatedAt.value = new Date().toISOString();
}
async function readPreviews(id: string, keys: string[], snapshot: DashboardFilters, signal: AbortSignal) {
 const result = await plantDashboardApi.previews(id, keys, snapshot, signal);
 const rows: Record<string, PlantDashboardPage['data']> = {};
 for (const key of keys) rows[key] = [];
 for (const plant of result.data) rows[plant.location.type + ':' + plant.location.id]?.push(plant);
 return rows;
}
async function ensurePreviews(keys: string[]) {
 const pending = [...new Set(keys)].filter(key => data.value?.groups?.[key] && !previewStates[key]);
 if (!pending.length || !site.value || !dashboardController) return;
 const current = sequence; const id = site.value.id; const signal = dashboardController.signal; const snapshot = criteria.value;
 pending.forEach(key => { previewStates[key] = 'loading'; });
 for (let offset = 0; offset < pending.length; offset += previewBatchSize) {
  const batch = pending.slice(offset, offset + previewBatchSize);
  try {
   const rows = await readPreviews(id, batch, snapshot, signal);
   if (current !== sequence || signal.aborted) return;
   Object.assign(previewRows.value, rows);
   batch.forEach(key => { previewStates[key] = 'ready'; });
  } catch (cause) {
   if (current !== sequence || signal.aborted) return;
   if (cause instanceof ApiError && [401, 403].includes(cause.status)) { failure(cause); return; }
   batch.forEach(key => { previewStates[key] = 'error'; });
  }
 }
}
function retryPreview(key: string) { delete previewStates[key]; void ensurePreviews([key]); }
watch([disclosures, loading, showLocations], () => { if (!planningMode.value && !loading.value) void ensurePreviews(visibleGroups()); });
watch([planningMode, showLocations], ([planning, locations]) => {
 if (planning || !locations) { manualPicks.clear(); batchSelection.value = []; batchOpen.value = false; }
});
watch(planningMode, active => {
 if (!active) return;
 if (loadingSites.value) return;
 sequence++;
 dashboardController?.abort();
 loading.value = false;
 error.value = '';
});
function failure(cause: unknown) {
 const code = cause instanceof ApiError ? cause.code : '';
 error.value = /^auth\.errors\.[A-Za-z]+$/.test(code) && te(code) ? code : 'auth.errors.requestFailed';
 if (cause instanceof ApiError && (cause.status === 401 || cause.status === 403)) { creatingPlant.value = false; data.value = null; updatedAt.value = null; site.value = null; siteCatalog.records.value = []; emit('siteChanged', null); emit('accessLost', cause); }
}
async function load() {
 if (!site.value || planningMode.value) return;
 const scope = JSON.stringify([site.value.id, filters.status, filters.phase, filters.strainId, filters.dueOnly]);
 if (scope !== pageScope) { roomPage.value = 1; zonePages.value = {}; pageScope = scope; }
 const selectedGroups = Object.keys(previewRows.value).filter(key => previewRows.value[key]!.some(plant => batchIds.value.has(plant.id)));
 dashboardController?.abort(); dashboardController = new AbortController();
 const current = ++sequence; const id = site.value.id; loading.value = true; error.value = '';
 try {
  const result = await readMetadata(id, criteria.value, dashboardController.signal);
  if (current !== sequence) return;
  manualPicks.clear();
  applyMetadata(result);
  previewRows.value = {};
  for (const key of Object.keys(previewStates)) delete previewStates[key];
  if (!linked() && filters.strainId && !strainOptions.value.some(row => row.id === filters.strainId)) {
   filters.strainId = ''; rememberFilters(); return;
  }
  await ensurePreviews([...visibleGroups(), ...selectedGroups]);
 } catch (cause) {
  if (current !== sequence) return;
  // A saved stage may have been removed from the cycle since the last visit.
  if (!linked() && cause instanceof ApiError && cause.status === 422 && (filters.phase || filters.strainId)) resetFilters();
  else failure(cause);
 } finally { if (current === sequence) { loading.value = false; void nextTick(restorePlantFocus); } }
}
function choose(id: string) {
 const selected = siteOptions.value.find(option => option.id === id);
 if (!selected || siteCatalog.loading.value || siteCatalog.failed.value || selected.disabled || site.value?.id === id) return;
 noSites.value = false; filters.strainId = ''; strainOptions.value = []; querySite.value = id;
 rememberFilters();
}
async function initialize() {
 const current = ++sequence; const previousSite = site.value; const selectedId = querySite.value;
 noSites.value = false; loading.value = true; loadingSites.value = true; error.value = '';
 if (!previousSite) { data.value = null; updatedAt.value = null; }
 try {
  siteCatalog.query.value = '';
  await siteCatalog.load();
  if (current !== sequence || siteCatalog.failed.value) return;
  const options = siteCatalog.records.value;
  if (!options.length) { site.value = null; data.value = null; updatedAt.value = null; noSites.value = true; emit('siteChanged', null); return; }
  let selected = options.find(option => option.id === selectedId) ?? (!previousSite && siteCatalog.chosen.value?.id === selectedId ? siteCatalog.chosen.value ?? undefined : undefined);
  if (!selected && selectedId) {
   const resolved = await sitePage(selectedId, 1);
   if (current !== sequence) return;
   selected = resolved.data.find(option => option.id === selectedId);
  } else selected ??= siteCatalog.chosen.value ?? undefined;
  if (selectedId && !selected && !previousSite && route.query.site) throw new ApiError(404, 'auth.errors.requestFailed');
  const nextSite = selected ?? options[0]!;
  site.value = nextSite;
  if (nextSite.id !== selectedId) {
   data.value = null; updatedAt.value = null; strainOptions.value = [];
   if (!linked()) filters.strainId = '';
  }
  emit('siteChanged', nextSite.id); loadingSites.value = false;
  if (queryString(route.query.site) === nextSite.id) await load();
 } catch (cause) { if (current === sequence) { data.value = null; site.value = null; failure(cause); } }
 finally { if (current === sequence) { loading.value = false; loadingSites.value = false; } }
}
async function loadScope() {
 if (!site.value || site.value.id !== querySite.value) {
  const selected = siteOptions.value.find(row => row.id === querySite.value && !row.disabled);
  if (!selected) { await initialize(); return; }
  site.value = selected; data.value = null; updatedAt.value = null; strainOptions.value = [];
  emit('siteChanged', selected.id);
 }
 await load();
}
function refreshDashboard() {
 if (planningMode.value && planning.value) return planning.value.reload();
 return initialize();
}
let polling = false;
function refreshPaused() {
 return document.hidden || loading.value || planningMode.value || batchOpen.value || batchSelection.value.length
  || creatingPlant.value || dialogOpen.value || channelTarget.value || Object.values(previewStates).includes('loading')
  || document.querySelector('[role="dialog"][aria-modal="true"], [role="combobox"][aria-expanded="true"]');
}
async function refreshVisible() {
 if (polling || !site.value || !dashboardController || refreshPaused()) return;
 if (!data.value) return load();
 const id = site.value.id; const snapshot = criteria.value; const signal = dashboardController.signal;
 const current = sequence;
 const obsolete = () => current !== sequence || signal.aborted || snapshot !== criteria.value || site.value?.id !== id;
 polling = true;
 try {
  // Stage a complete refresh so keyed cards stay mounted while previews are in flight.
  const result = await readMetadata(id, snapshot, signal);
  if (obsolete() || refreshPaused()) return;
  const keys = visibleGroups().filter(key => result.groups?.[key]);
  const rows: Record<string, PlantDashboardPage['data']> = {};
  for (let offset = 0; offset < keys.length; offset += previewBatchSize) {
   Object.assign(rows, await readPreviews(id, keys.slice(offset, offset + previewBatchSize), snapshot, signal));
   if (obsolete() || refreshPaused()) return;
  }
  if (visibleGroups().some(key => result.groups?.[key] && !rows[key])) return;
  applyMetadata(result);
  previewRows.value = rows;
  for (const key of Object.keys(previewStates)) if (!rows[key]) delete previewStates[key];
  for (const key of keys) previewStates[key] = 'ready';
  void ensurePreviews(visibleGroups());
 } catch (cause) {
  // Keep the last successful snapshot on transient errors and retry on the next tick.
  if (obsolete()) return;
  if (cause instanceof ApiError && [401, 403].includes(cause.status)) failure(cause);
  else if (cause instanceof ApiError && cause.status === 422 && !refreshPaused()) await load();
  else backgroundFailed.value = true;
 } finally { polling = false; }
}
onMounted(() => {
 void initialize();
 interval = setInterval(refreshVisible, 60_000);
});
onUnmounted(() => { dashboardController?.abort(); sequence++; if (interval) clearInterval(interval); });

const { available: updateAvailable, applying: updating, failed: updateFailed, apply: applyUpdate } = pwaUpdate;
const { running: synchronizingOfflineChanges } = useOfflineSync();
const batchPlants = computed(() => {
 const visible = new Set(visibleGroups());
 return groups.value.flatMap(room => room.zones.flatMap(zone => visible.has(zone.key) ? zone.plants : []));
});
// Only restore individually checked cards when they become visible again.
watch(batchPlants, plants => {
 if (!manualPicks.size) return;
 const restored = plants.filter(plant => manualPicks.has(plant.id) && !batchIds.value.has(plant.id) && (plant.canManage || plant.canDelete));
 if (restored.length) selectMany(restored.map(plant => plant.id), true);
});
const selectionHeader = ref<HTMLElement | null>(null);
</script>
<template><PlantRegistry v-if="creatingPlant" detail-only initial-action="create" :can-manage="canManage" :initial-location="creationLocation" @close="closeCreation" @created="plantCreated" @access-lost="failure" />
 <PlantRegistry v-if="selectedPlantId" :siblings="planningMode ? [] : batchPlants" detail-only :initial-plant-id="selectedPlantId" :initial-action="selectedPlantAction" :can-manage="planningMode && canManage" @close="closePlant" @changed="planningMode ? planning?.reload() : load()" @access-lost="failure" />
 <section class="plant-home" data-testid="plant-home"><PlantLifecycleDialog v-if="lifecycleTarget" :plant-id="lifecycleTarget.id" :name="lifecycleTarget.name" :action="lifecycleTarget.action" @close="lifecycleTarget = null" @saved="actionSaved" @access-lost="failure" />
  <PlantChannelDialog v-if="channelTarget" :plant-id="channelTarget.id" :name="channelTarget.name" @close="channelTarget = null"
   @saved="channelTarget = null; load()" @access-lost="channelTarget = null; failure($event)" />
  <PlantWateringDialog v-if="waterTarget" :plant-id="waterTarget.id" :name="waterTarget.name" @close="waterTarget = null" @saved="actionSaved" @access-lost="failure" />
  <Message v-if="updateAvailable" type="info">
   <div class="pwa-update-notice">
    <span role="status">{{ t(updateFailed ? 'pwa.updateFailed' : 'pwa.updateAvailable') }}</span>
    <Button size="small" type="primary" :loading="updating" :disabled="synchronizingOfflineChanges" @click="applyUpdate">
     <template #icon><AppIcon name="refresh" /></template>{{ t('pwa.update') }}
    </Button>
   </div>
  </Message>
  <div class="dashboard-top">
   <div class="home-heading">
    <PageTitle :icon="planningMode ? 'calendar' : 'leaf'">{{ t(planningMode ? 'plantHome.planningTitle' : 'plantHome.title') }}</PageTitle>
    <small v-if="!planningMode && updatedAt" class="metric-updated" :class="{ 'refresh-failed': refreshFailed }"><AppIcon :name="refreshFailed ? 'warning' : 'clock'" /><span>{{ t(refreshFailed ? 'plantHome.refreshFailed' : 'plantHome.updated') }} <time :datetime="updatedAt" :title="formatDateTime(updatedAt, locale)">{{ formatDateTime(updatedAt, locale, 'time') }}</time></span></small>
   </div>
   <div class="dashboard-toolbar"><div class="site-controls"><label class="site-selector" for="dashboard-site"><AppIcon :name="locationIcons.site" /><span class="site-label">{{ t('plantHome.site') }}</span><select v-app-select="{ filter: $t('selectControl.filter'), empty: $t('selectControl.empty'), query: siteCatalog.query.value, onSearch: siteCatalog.search, pending: siteCatalog.loading.value || siteCatalog.failed.value, failed: siteCatalog.failed.value, more: siteCatalog.more.value && !siteCatalog.failed.value ? { label: siteCatalog.loading.value ? t('selectControl.loading') : t('selectControl.more'), load: siteCatalog.loadMore } : undefined }" id="dashboard-site" :aria-label="t('plantHome.chooseSite')" :value="site?.id ?? ''" :disabled="loadingSites || !siteCatalog.initialized.value" @change="choose(($event.target as HTMLSelectElement).value)"><option v-if="!siteOptions.length" value="">{{ t(loadingSites ? 'plantHome.loading' : noSites ? 'plantHome.noSites' : 'plantHome.chooseSite') }}</option><option v-for="option in siteOptions" :key="option.id" :value="option.id" :disabled="siteCatalog.loading.value || siteCatalog.failed.value || option.disabled">{{ option.name }}</option></select></label></div>
   <div ref="selectionHeader" class="page-actions dashboard-actions">
    <DashboardOptions v-if="!planningMode" @reset="resetFilters" />
    <ListActionButton v-if="!planningMode && showChannels && hasLocationChannels" class="dashboard-channels-toggle" :icon="channelsExpanded ? 'eye' : 'eyeOff'" :label="t(channelsExpanded ? 'plantHome.collapseChannels' : 'plantHome.expandChannels')" :aria-expanded="channelsExpanded" @click="toggleAllChannels" />
    <ListActionButton icon="calendar" class="dashboard-planning-toggle" :label="t('plantHome.planningMode')" :aria-pressed="planningMode" @click="mode = planningMode ? 'cards' : 'planning'" />
    <div v-if="planningMode && canManage" ref="planningSelectionHeader" class="dashboard-planning-selection" />
    <ListActionButton class="refresh-button" icon="refresh" :label="t(planningMode ? 'plantHome.refreshPlanning' : 'plantHome.refresh')" :disabled="loading || planning?.loading" :loading="loading || planning?.loading" @click="refreshDashboard" />
    <Button v-if="canManage" class="dashboard-create list-action-button" data-action-icon="plus" :disabled="loadingSites || !site" @click="createPlant" :aria-label="t('plants.add')" :title="t('plants.add')" type="primary"><AppIcon name="plus" /></Button></div></div>
  </div>
  <Message v-if="siteCatalog.failed.value" type="error" closable role="alert">{{ t('auth.errors.requestFailed') }} <Button attr-type="button" :aria-label="t('collection.refresh')" type="default" :disabled="siteCatalog.loading.value || loadingSites" @click="data ? siteCatalog.load(siteCatalog.retryPage.value) : initialize()"><template #icon><AppIcon name="refresh" /></template><span>{{ t('actions.refresh') }}</span></Button></Message>
  <Message v-if="creationNotice" closable type="success" role="status">{{ t(creationNotice > 1 ? 'plants.batchCreated' : 'plants.created', { count: creationNotice }) }}</Message>
  <Message v-if="error" closable type="error" role="alert">{{ t(error) }}</Message>
  <CulturePlanning v-if="planningMode && site" :key="site.id" ref="planning" :dashboard-site-id="site.id" :can-manage="canManage" :selection-target="planningSelectionHeader" @open="openPlant" @access-lost="failure" />
  <template v-if="!planningMode">
  <p v-if="!updatedAt && !noSites" class="metric-update-pending" role="status">{{ t(loading ? 'plantHome.firstUpdatePending' : 'plantHome.notUpdated') }}</p>
  <PlantBatchActions v-if="showLocations" dashboard :selection-target="selectionHeader" v-model="batchSelection" :plants="batchPlants" @select-all="manualPicks.clear()" :disabled="loading || previewBusy" @opened="batchOpen = $event" @changed="load()" @access-lost="emit('accessLost', $event)" />
  <div class="dashboard-sections">
   <div v-if="hiddenFilters" class="dashboard-filter-notice">
    <AppIcon name="filters" />{{ t('plantHome.display.filtered') }}
    <button class="filter-reset" type="button" :disabled="loading" @click="resetFilters">{{ t('plantHome.resetFilters') }}</button>
   </div>
   <template v-for="section in sections" :key="section">
  <div v-if="section === 'summary' && data" class="home-metrics"><component v-for="key in ['plants', 'planned', 'due', 'strains'] as const" :key="key" :is="key === 'strains' ? 'div' : 'button'" class="metric-tile" :data-metric="key" :class="{ 'metric-switch': key !== 'strains', selected: key !== 'strains' && metricSelection[key] }" :type="key === 'strains' ? undefined : 'button'" :aria-label="key === 'strains' ? undefined : t(`plantHome.${metricFilterLabels[key]}`)" :aria-pressed="key === 'strains' ? undefined : metricSelection[key]" :disabled="key === 'strains' ? undefined : loading" @click="selectMetric(key)">
    <span class="metric-icon"><AppIcon :name="metricIcons[key]" /></span>
    <span class="metric-label">{{ t(hasFilters && key === 'plants' ? 'plantHome.matchingPlants' : `plantHome.${key}`) }}</span>
    <strong :data-testid="`home-${key}`">{{ data.summary[key] ?? 0 }}</strong>
   </component>
  </div>
  <form v-else-if="section === 'filters' && site" class="dashboard-tools" :aria-label="t('plantHome.filters')" @submit.prevent="collectionQuery.apply()"><div class="dashboard-field"><label for="dashboard-phase">{{ t('plantHome.phaseFilter') }}</label><div class="phase-select"><PlantPhaseIcon v-if="filters.phase" :phase="filters.phase" /><select v-app-select="{ filter: $t('selectControl.filter'), empty: $t('selectControl.empty') }" id="dashboard-phase" v-model="filters.phase" @change="rememberFilters" :disabled="loading || filters.status === 'planned'"><option value="">{{ t('plantHome.allPhases') }}</option><option v-for="phase in plantPhases.filter(value => value !== 'archived' && value !== 'planned')" :key="phase" :value="phase">{{ phaseLabel(phase, t) }}</option></select></div></div>
   <div class="dashboard-field"><label for="dashboard-strain">{{ t('plantHome.strainFilter') }}</label><select v-app-select="{ filter: $t('selectControl.filter'), empty: $t('selectControl.empty') }" id="dashboard-strain" v-model="filters.strainId" @change="rememberFilters" :disabled="loading"><option value="">{{ t('plantHome.allStrains') }}</option><option v-for="strain in strainOptions" :key="strain.id" :value="strain.id">{{ strain.name }}</option></select></div>
   <div class="dashboard-field"><label for="dashboard-sort" :title="t('plantHome.sortHelp')">{{ t('plantHome.sort') }}</label><select v-app-select="{ filter: $t('selectControl.filter'), empty: $t('selectControl.empty') }" id="dashboard-sort" v-model="filters.sort" @change="rememberFilters" :disabled="loading"><option v-for="sort in dashboardSorts" :key="sort" :value="sort">{{ t(`plantHome.sorts.${sort}`) }}</option></select></div>
   <div class="dashboard-filter-actions">
    <DashboardViews :key="site.id" :site="site" :filters="filters" :strains="strainOptions" :disabled="loading || !data" @apply="Object.assign(filters, $event); rememberFilters()" />
    <button class="filter-reset" :aria-label="t('plantHome.resetFilters')" type="button" :disabled="loading || (!hasFilters && filters.status === 'active' && filters.sort === 'name_asc')" @click="resetFilters"><AppIcon name="refresh" class="button-icon" />{{ t('actions.reset') }}</button></div></form>
  <template v-else-if="section === 'locations' && data">
  <div class="dashboard-results"><div v-if="!data.meta.total && !groups.length" class="home-empty"><span class="empty-symbol"><AppIcon :name="filters.status === 'planned' ? 'seed' : 'leaf'" /></span><h3>{{ t(hasFilters ? 'plantHome.noFilteredPlants' : filters.status === 'planned' ? 'plantHome.noPlanned' : 'plantHome.noActive') }}</h3><p>{{ t(hasFilters ? 'plantHome.noFilteredPlantsHelp' : filters.status === 'planned' ? 'plantHome.noPlannedHelp' : 'plantHome.noActiveHelp') }}</p></div>
   <details v-for="room in groups" :key="disclosureKey('room', room.id)" class="home-room" :open="disclosures[disclosureKey('room', room.id)]" @toggle="rememberDisclosure(disclosureKey('room', room.id), $event)"><DisclosureSummary :level="1" :icon="locationIcons[room.id === 'site' ? 'site' : 'room']" class="room-heading"><h3>{{ room.name }}</h3><nav v-if="room.pagination && room.pagination.last_page > 1" class="room-zone-pagination" :aria-label="t('plantHome.zonePages', { name: room.name })" @click.stop @keydown.stop><ListActionButton icon="arrowLeft" :label="t('plantHome.previousZones', { name: room.name })" :disabled="loading || room.pagination.current_page <= 1" @click.prevent="changeZonePage(room.id, room.pagination!.current_page - 1)" />
     <span>{{ room.pagination.current_page }} / {{ room.pagination.last_page }}</span>
     <ListActionButton icon="arrow" :label="t('plantHome.nextZones', { name: room.name })" :disabled="loading || room.pagination.current_page >= room.pagination.last_page" @click.prevent="changeZonePage(room.id, room.pagination!.current_page + 1)" /></nav></DisclosureSummary>
    <LocationReadings v-if="showChannels && disclosures[disclosureKey('room', room.id)]" :site-id="site?.id" :location-key="`${room.id === 'site' ? 'site' : 'room'}:${room.id === 'site' ? site?.id : room.id}`" :total="data?.locationReadingsMeta?.[`${room.id === 'site' ? 'site' : 'room'}:${room.id === 'site' ? site?.id : room.id}`]?.total" :context-key="`dashboard:${site?.id}:room:${room.id}`" :readings="data?.locationReadings?.[`${room.id === 'site' ? 'site' : 'room'}:${room.id === 'site' ? site?.id : room.id}`] ?? []" @access-lost="failure" />
    <component :is="zone.id === 'room' ? 'section' : 'details'" v-for="zone in room.zones" :key="zone.key" class="home-zone" v-bind="zone.id === 'room' ? {} : { open: disclosures[disclosureKey('zone', zone.key)] }" @toggle="zone.id !== 'room' && rememberDisclosure(disclosureKey('zone', zone.key), $event)"><DisclosureSummary :level="2" :icon="locationIcons.zone" v-if="zone.id !== 'room'" class="zone-heading"><h4>{{ zone.name }}</h4><span class="zone-total">{{ t('plantHome.zonePlants', zone.total) }}</span></DisclosureSummary>
     <h4 v-else-if="zone.name" class="unassigned-heading"><AppIcon :name="locationIcons[zone.location.type]" />{{ zone.name }}</h4>
     <template v-if="disclosures[disclosureKey('room', room.id)] && (zone.id === 'room' || disclosures[disclosureKey('zone', zone.key)])"><LocationReadings v-if="showChannels && zone.id !== 'room'" :site-id="site?.id" :location-key="zone.key" :total="data?.locationReadingsMeta?.[zone.key]?.total" :context-key="`dashboard:${zone.key}`" :readings="data?.locationReadings?.[zone.key] ?? []" @access-lost="failure" /><p v-if="previewStates[zone.key] === 'loading'" class="zone-preview-status" role="status">{{ t('plantHome.loading') }}</p>
      <div v-else-if="previewStates[zone.key] === 'error'" class="zone-preview-status" role="alert"><span>{{ t('auth.errors.requestFailed') }}</span><Button type="default" @click="retryPreview(zone.key)"><template #icon><AppIcon name="refresh" /></template><span>{{ t('actions.retry') }}</span></Button></div>
      <div v-if="previewStates[zone.key] === 'ready' || zone.total > galleryLimit" class="zone-gallery" tabindex="0" role="region" :aria-label="t('plantHome.zoneGallery', { name: zone.name || room.name })">
       <template v-if="previewStates[zone.key] === 'ready'">
        <PlantPhotoCard v-for="plant in zone.plants" :key="plant.id" :plant="plant" :compact="layout.compact" selectable :selected="batchIds.has(plant.id)" :loading="loading" :data-testid="`plant-card-${plant.id}`"
         @changed="load()" @access-lost="failure" @select="toggleBatch(plant.id, $event)" @configure-channels="channelTarget = plant" @open="openPlant(plant.id)" @water="waterTarget = { id: plant.id, name: plant.name }" @maintenance="openPlant(plant.id, 'maintenance')" @edit="openPlant(plant.id, 'edit')" @lifecycle="plant.nextAction && (lifecycleTarget = { id: plant.id, name: plant.name, action: plant.nextAction })" />
       </template>
       <button v-if="zone.total > galleryLimit" type="button" class="zone-gallery-more" :aria-label="t('plantHome.viewZonePlants', { name: zone.name || room.name, count: zone.total })" @click="emit('browsePlants', { location: zone.location, status: criteria.status, phase: filters.phase || undefined })">
        <span class="zone-gallery-more-icon"><AppIcon name="arrow" /></span>
        <span>{{ t('plantHome.viewAllPlants', { count: zone.total }) }}</span>
       </button>
      </div></template></component></details></div>
  <CollectionPagination v-if="data?.room_meta && data.room_meta.last_page > 1" :page="data.room_meta.current_page" :last-page="data.room_meta.last_page" :total="data.room_meta.total" :disabled="loading" :label="t('plantHome.roomPages')" @page="changeRoomPage" />
  </template>
   </template>
  </div>
  </template>
  <p v-if="loading" class="loading-state" role="status">{{ t('plantHome.loading') }}</p>
  <div v-if="noSites && !loading && !error" class="home-empty"><span class="empty-symbol"><AppIcon :name="locationIcons.site" /></span><h3>{{ t('plantHome.noSites') }}</h3><p>{{ t('plantHome.noSitesHelp') }}</p></div></section></template>
<style scoped>
.room-zone-pagination { display: flex; align-items: center; gap: var(--ui-control-gap); margin-inline-start: auto; flex-shrink: 0; font-size: .7rem; font-weight: 400; white-space: nowrap; }
.room-heading > h3 { flex: 1; min-width: 0; }
/* Use one vertical gap between visible blocks within each disclosure. */
.dashboard-filter-notice { display: flex; align-items: center; gap: var(--ui-icon-gap); color: var(--theme-muted); font-size: .8rem; }
.dashboard-filter-notice svg { width: 1rem; height: 1rem; }
.dashboard-filter-notice .filter-reset { margin-inline-start: auto; }
.dashboard-sections, .dashboard-results { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--ui-content-gap); }
.home-room > :deep(:not(:first-child)),
.home-zone > :deep(:not(:first-child)) { margin-block-start: var(--ui-content-gap); }
.home-zone > .zone-heading {
 border: 1px solid color-mix(in srgb, var(--theme-focus) 25%, var(--theme-border));
 background: color-mix(in srgb, var(--theme-focus) 10%, var(--theme-surface));
}
.home-zone > .zone-heading:hover { background: color-mix(in srgb, var(--theme-focus) 17%, var(--theme-surface)); }
.unassigned-heading { display: flex; align-items: center; gap: var(--space-1-5); margin: 0 var(--space-3); color: var(--theme-muted); font-size: .75rem; font-weight: 550; }
.unassigned-heading svg { width: .9rem; height: .9rem; flex-shrink: 0; }

.zone-preview-status { margin: 0; display: flex; align-items: center; gap: var(--space-3); font-size: .8rem; color: var(--theme-muted); }
.zone-gallery { display: flex; align-items: flex-start; gap: var(--ui-grid-gap); overflow-x: auto; overscroll-behavior-x: contain; scroll-snap-type: x proximity; scrollbar-width: thin; scrollbar-color: var(--theme-border) transparent; padding-inline: var(--space-0-5); }
.zone-gallery > :deep(.photo-plant) { flex: 0 0 min(20rem, 100%); width: min(20rem, 100%); max-width: 100%; scroll-snap-align: start; }
.zone-gallery:focus-visible { outline: 2px solid var(--theme-focus); outline-offset: 2px; border-radius: .6rem; }
.zone-gallery-more {
 display: flex;
 flex: 0 0 min(9rem, 100%);
 align-self: stretch;
 flex-direction: column;
 align-items: center;
 justify-content: center;
 gap: var(--space-2);
 min-height: 5.5rem;
 padding: var(--space-3);
 border: 1px solid var(--theme-border);
 border-radius: .8rem;
 background: var(--theme-subtle);
 color: var(--theme-accent);
 font: inherit;
 font-size: .8rem;
 font-weight: 600;
 text-align: center;
 cursor: pointer;
 scroll-snap-align: end;
}
.zone-gallery-more:hover { border-color: var(--theme-accent); background: var(--theme-surface); }
.zone-gallery-more:focus-visible { outline: 2px solid var(--theme-focus); outline-offset: -3px; }
.zone-gallery-more-icon { display: grid; place-items: center; width: 2rem; height: 2rem; border-radius: 50%; background: var(--theme-surface); }
.zone-gallery-more-icon svg { width: 1rem; height: 1rem; }

.plant-home { min-width: 0; container: dashboard / inline-size; }
.dashboard-top {
 display: flex;
 align-items: center;
 justify-content: space-between;
 flex-wrap: wrap;
 gap: var(--ui-content-gap);
 margin-bottom: var(--ui-content-gap);
}
.home-heading { display: flex; align-items: center; flex-wrap: wrap; gap: var(--ui-control-gap) var(--ui-grid-gap); }
.dashboard-toolbar { display: flex; min-width: 0; align-items: center; justify-content: space-between; gap: var(--ui-grid-gap); flex: 1 1 29rem; max-width: 38rem; }
.zone-total {
 flex-shrink: 0;
 padding: var(--space-1) var(--space-2);
 font-size: .72rem;
 font-weight: 600;
 font-variant-numeric: tabular-nums;
 border-radius: 2rem;
 background: var(--theme-surface);
 color: var(--theme-muted);
}
.site-controls { display: flex; min-width: 0; flex: 1; }
.site-selector { position: relative; display: flex; align-items: center; gap: var(--space-2); min-width: 0; flex: 1; height: var(--app-control-height); box-sizing: border-box; padding: 0 var(--space-3); border: 1px solid var(--theme-border, #dee6d9); border-radius: .6rem; background: var(--theme-surface, #fff); color: var(--theme-text, #33523d); cursor: pointer; font: inherit; }
.site-selector .site-label { color: var(--theme-muted, #63745e); flex-shrink: 0; font-size: .8rem; font-weight: 650; line-height: 1.45; }
.site-selector:has(select:disabled) { opacity: .65; cursor: default; }
.site-selector:focus-within { outline: 2px solid var(--theme-focus, #648752); outline-offset: 2px; }
.site-controls svg, .dashboard-create svg { width: 1rem; height: 1rem; flex-shrink: 0; }
.dashboard-create { flex-shrink: 0; }
.dashboard-channels-toggle[aria-expanded="false"] { color: var(--theme-accent); background: var(--theme-subtle); }
.dashboard-planning-toggle[aria-pressed="true"] { color: var(--theme-accent); background: var(--theme-subtle); }
.dashboard-planning-selection:empty { display: none; }
.dashboard-tools {
 display: grid;
 grid-template-columns: repeat(3, minmax(0, 1fr)) auto;
 align-items: end;
 gap: var(--ui-grid-gap);
 padding: var(--ui-compact-inset);
 border: 1px solid var(--theme-border);
 border-radius: .9rem;
 background: var(--theme-surface);
}
.dashboard-field { min-width: 0; }
.dashboard-field label { display: block; font-size: .75rem; color: var(--theme-muted); margin-bottom: var(--ui-field-gap); }
.dashboard-filter-actions { display: flex; flex-wrap: wrap; gap: var(--ui-control-gap); align-items: center; justify-content: center; min-height: var(--app-control-height); }
.filter-reset { border: 0; background: transparent; color: var(--theme-muted); text-decoration: underline; text-underline-offset: .2em; font: inherit; font-size: .75rem; cursor: pointer; }
.filter-reset:disabled { opacity: .6; cursor: default; }
.home-metrics { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: var(--ui-grid-gap); }
.metric-tile {
 --metric-color: var(--theme-accent);
 display: grid;
 grid-template-columns: auto minmax(0, 1fr);
 grid-template-areas: "icon label" "icon value";
 align-items: center;
 align-content: center;
 gap: var(--space-1) var(--ui-grid-gap);
 min-width: 0;
 padding: var(--ui-card-inset);
 border: 1px solid var(--theme-border);
 border-radius: .9rem;
 text-align: start;
 font: inherit;
 color: var(--theme-text);
 background: var(--theme-surface);
}
.metric-tile[data-metric="planned"] { --metric-color: var(--theme-info); }
.metric-tile[data-metric="due"] { --metric-color: var(--theme-warning); }
.metric-tile[data-metric="strains"] { --metric-color: var(--theme-success); }
.metric-icon {
 grid-area: icon;
 display: grid;
 place-items: center;
 width: 2.5rem;
 aspect-ratio: 1;
 border-radius: .8rem;
 color: color-mix(in srgb, var(--metric-color) 65%, var(--theme-text));
 background: color-mix(in srgb, var(--metric-color) 12%, var(--theme-surface));
}
.metric-icon svg { width: 1.25rem; height: 1.25rem; }
.metric-label { grid-area: label; color: var(--theme-muted); font-weight: 550; font-size: .8rem; line-height: 1.25; overflow-wrap: anywhere; }
.metric-tile strong { grid-area: value; font-size: 1.5rem; font-weight: 700; font-variant-numeric: tabular-nums; line-height: 1.1; overflow-wrap: anywhere; }
.metric-switch { cursor: pointer; }
.metric-switch:enabled:hover, .metric-switch.selected {
 background: color-mix(in srgb, var(--metric-color) 7%, var(--theme-surface));
 border-color: var(--metric-color);
}
.metric-switch.selected .metric-icon { background: var(--metric-color); color: var(--theme-surface); }
.metric-switch.selected[data-metric="plants"] .metric-icon { color: var(--theme-accent-text); }
.metric-switch.selected .metric-label { color: var(--theme-text); }
.metric-switch:disabled { cursor: default; opacity: .65; }
.metric-updated { display: inline-flex; align-items: center; gap: var(--ui-icon-gap); color: var(--theme-muted); font-size: .75rem; }
.metric-updated svg { width: .9rem; height: .9rem; flex-shrink: 0; }
.metric-updated time { white-space: nowrap; font-variant-numeric: tabular-nums; }
.metric-updated.refresh-failed { color: var(--theme-warning); }
.metric-update-pending { color: var(--theme-muted); font-size: .75rem; }
@container dashboard (max-width: 54rem) {
 .home-heading { flex: 1 0 100%; justify-content: space-between; }
 .dashboard-toolbar { max-width: none; }
 .metric-tile { padding: var(--ui-compact-inset); column-gap: var(--ui-control-gap); }
 .metric-icon { width: 2rem; border-radius: .65rem; }
 .metric-icon svg { width: 1.05rem; height: 1.05rem; }
}
@container dashboard (max-width: 42rem) {
 .dashboard-tools, .home-metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); }
 .dashboard-actions { flex: 0 0 auto; flex-wrap: nowrap; }
 .metric-label { font-size: .75rem; }
 .metric-tile strong { font-size: 1.25rem; }
 .dashboard-toolbar { gap: var(--ui-control-gap); }
 .dashboard-toolbar .site-label { display: none; }
 .site-selector { padding-inline: var(--space-2); gap: var(--space-1); }
}
@container dashboard (max-width: 25rem) {
 .metric-tile { grid-template-areas: "icon value" "label label"; align-content: start; }
 .dashboard-toolbar { flex-wrap: wrap; }
 .site-controls { flex-basis: 100%; }
 .dashboard-actions { margin-inline-start: auto; }
}
.home-empty { display: flex; flex-direction: column; align-items: center; justify-content: center; min-height: 20rem; padding: var(--space-8); border: 1px dashed var(--theme-border, #cfdbca); border-radius: 1.2rem; text-align: center; background: var(--theme-surface, #fbfcf8); }.empty-symbol { display: grid; place-items: center; background: var(--theme-subtle, #edf3e7); border-radius: 1.5rem; width: 5rem; height: 5rem; color: var(--theme-muted, #91a77e); margin-bottom: var(--ui-content-gap); }.empty-symbol svg { width: 2.5rem; height: 2.5rem; }.home-empty h3 { font-size: 1.15rem; letter-spacing: -.03em; }.home-empty p { font-size: .8rem; color: var(--theme-muted, #63745e); max-width: 28rem; line-height: 1.8; }.loading-state { color: var(--theme-muted, #63745e); padding: var(--space-8) 0; }button:focus-visible { outline: 2px solid var(--theme-focus, #648752); outline-offset: -3px; }.refresh-button:disabled { opacity: .5; }h3, h4 { overflow-wrap: anywhere; }
@media (prefers-reduced-motion: reduce) { .photo-plant { transition: none; }.photo-plant:hover { transform: none; } }
.pwa-update-notice {
 display: flex;
 flex-wrap: wrap;
 align-items: center;
 justify-content: space-between;
 gap: var(--ui-content-gap);
}
</style>
