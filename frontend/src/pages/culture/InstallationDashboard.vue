<script setup lang="ts">
import PlantLabel from '../../components/PlantLabel.vue';
import { useOperationsMessages } from '../../lib/operations-messages';
import { queryString, usePathChoice, useRecordQuery } from '../../lib/route-query';
import { registerModuleMessages } from '../../lib/locale-messages';
import ResetFilters from '../../components/ResetFilters.vue';
import { computed, defineAsyncComponent, onMounted, onUnmounted, ref, toRef, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import AppTabs from '../../components/AppTabs.vue';
import { cultureTabs } from '../../tab-paths';
import { NCard as Card, NProgress, NTab, NTag } from 'naive-ui';
import { RouterLink } from 'vue-router';
import { panelPaths } from '../../router';
import CollectionPagination from '../../components/CollectionPagination.vue';
import LocationTrail from '../../components/LocationTrail.vue';
import PlantPhaseIcon from '../../components/PlantPhaseIcon.vue';
import Message from '../../components/AppMessage.vue';
import PageTitle from '../../components/PageTitle.vue';
import AppIcon from '../../components/AppIcon.vue';
import ListActionButton from '../../components/ListActionButton.vue';
import InsightChart from '../../components/InsightChart.vue';
import InsightOptions from '../../components/InsightOptions.vue';
import ReferenceSelect from '../../components/ReferenceSelect.vue';
import { ApiError } from '../../api/auth';
import { insightsApi, type CultureOverview } from '../../api/insights';
import type { DashboardModule } from '../../api/dashboard';
import { locationsApi } from '../../api/locations';
import { useInsightPreferences } from '../../lib/insight-preferences';
import { queryField, useCollectionQuery } from '../../lib/collection-query';
import { formatDateTime, instanceDisplaySettings } from '../../lib/date-time';
import { actionDelay } from '../../lib/action-delay';
import { phaseLabel } from '../../lib/lifecycle';
import en from '../../locales/en/plants.json';
import fr from '../../locales/fr/plants.json';
const CulturePlanning = defineAsyncComponent(() => import('./CulturePlanning.vue'));
const ReportExportsDialog = defineAsyncComponent(() => import('../../components/ReportExportsDialog.vue'));
const exportOpen = ref(false);
const tab = ref<keyof typeof cultureTabs>('overview');
usePathChoice(tab, cultureTabs);
const planningSelectionTarget = ref<HTMLElement | null>(null);
const planning = ref<InstanceType<typeof CulturePlanning> | null>(null);
function reload() { return tab.value === 'planning' ? planning.value?.reload() : load(); }
const siteName = ref('');
const PlantRegistry = defineAsyncComponent(() => import('./PlantRegistry.vue'));
defineProps<{ embedded?: boolean; canManageIntegrations?: boolean; canManage?: boolean }>();
const emit = defineEmits<{ close: []; open: [module: DashboardModule]; accessLost: [cause: ApiError] }>();
const { t, locale, mergeLocaleMessage } = useI18n({ useScope: 'global' }); registerModuleMessages(mergeLocaleMessage, { en: { plants: en }, fr: { plants: fr } });
useOperationsMessages();
const prefs = useInsightPreferences('culture', { site: '', days: 7, sections: ['summary', 'stages', 'strains', 'locations', 'activity', 'upcoming'] });
if (![7, 30].includes(prefs.days)) prefs.days = 7;
const data = ref<CultureOverview | null>(null); const loading = ref(false); const error = ref(''); const plantRoute = useRecordQuery('plant');
const plantId = computed<string | null>({ get: () => queryString(plantRoute.route.query.plant) || null, set: value => { if (value) void plantRoute.open(value); else void plantRoute.close(); } }); let sequence = 0;
const locationPage = ref(1); let loadedScope = '';
const currentScope = () => JSON.stringify([prefs.site, prefs.days]);
const sitePage = async (search: string, page: number) => { const result = await locationsApi.list('sites', search, page); return { ...result, data: result.data.map(row => ({ id: row.id, name: row.name, detail: '' })) }; };
const options = computed(() => ['summary', 'stages', 'strains', 'locations', 'activity', 'upcoming'].map(id => ({ id, label: t(`insights.${id}`) })));
const phases = computed(() => Object.entries(data.value?.plants.byPhase ?? {}).filter(([phase, count]) => !['planned', 'maturation', 'archived'].includes(phase) && count > 0));
const stageLabels = computed(() => phases.value.map(([phase]) => phaseLabel(phase, t)));
const stageSeries = computed(() => [{ label: t('insights.active'), values: phases.value.map(([, count]) => count) }]);
const activeStrains = computed(() => data.value?.strains.filter(row => row.active > 0) ?? []);
const strains = computed(() => activeStrains.value.slice(0, 10));
const upcoming = computed(() => {
 const now = Date.parse(data.value?.generatedAt ?? '');
 return data.value?.upcoming.map(plant => ({
  ...plant, delay: Date.parse(plant.dueAt) <= now ? actionDelay(plant.dueAt, now) : null,
 })) ?? [];
});
const locationLast = computed(() => Math.max(1, Math.ceil((data.value?.locations.length ?? 0) / 10)));
const locations = computed(() => data.value?.locations.slice((locationPage.value - 1) * 10, locationPage.value * 10) ?? []);
const activityLabels = computed(() => {
 const format = new Intl.DateTimeFormat(locale.value, { day: 'numeric', month: 'short', timeZone: 'UTC' });
 return data.value?.activity.map(row => format.format(new Date(`${row.day}T00:00:00Z`))) ?? [];
});
const activitySeries = computed(() => (['waterings', 'maintenance', 'transitions'] as const).map(field => {
 const values = data.value?.activity.map(row => row[field]) ?? [];
 return { label: t(`insights.${field}`), values, total: values.reduce((sum, value) => sum + value, 0) };
}));
function fail(cause: unknown) { error.value = 'auth.errors.requestFailed'; if (cause instanceof ApiError && [401,403].includes(cause.status)) { data.value = null; plantId.value = null; emit('accessLost', cause); } }
async function load() { const requestedScope = currentScope(); const current = ++sequence; loading.value = true; error.value = ''; data.value = null; try { const result = await insightsApi.culture(prefs.site, prefs.days); if (current === sequence) { data.value = result; loadedScope = requestedScope; locationPage.value = Math.min(locationPage.value, locationLast.value); } } catch (cause) { if (current === sequence) fail(cause); } finally { if (current === sequence) loading.value = false; } }
const shown = (section: string) => prefs.sections.includes(section);
const visible = computed(() => options.value.some(option => shown(option.id)));
const collectionQuery = useCollectionQuery({ paths: [cultureTabs.overview], page: locationPage, fields: { site: queryField.identifier(toRef(prefs, 'site')), days: queryField.integer(toRef(prefs, 'days'), [7, 30]) }, load: target => { if (data.value && loadedScope === currentScope()) { locationPage.value = target; return; } return load(); } });
onMounted(() => { if (tab.value === 'overview') void load(); }); onUnmounted(() => { sequence++; });
watch(tab, value => { if (value === 'overview' && !data.value) void load(); });
</script>
<template>
 <Card class="insight-workspace insights-page" data-testid="culture-overview">
  <template #header>
   <div class="card-heading-block">
    <div class="insight-heading">
     <PageTitle icon="chart">{{ t('insights.overview') }}</PageTitle>
     <div class="insight-actions">
      <ListActionButton v-if="tab === 'overview'" icon="download" :label="t('insights.export')" :disabled="loading || !data || !visible" @click="exportOpen = true" />
      <InsightOptions v-if="tab === 'overview'" v-model="prefs.sections" :options="options" />
      <div v-if="tab === 'planning' && canManage" ref="planningSelectionTarget" class="planning-header-selection" />
      <ListActionButton icon="refresh" :label="t('insights.refresh')" :loading="tab === 'planning' ? planning?.loading : loading" @click="reload" />
      <ListActionButton v-if="!embedded" icon="close" :label="t('insights.close')" @click="emit('close')" />
     </div>
    </div>
    <div class="card-subtitle">{{ t('insights.overviewHelp') }}</div>
   </div>
  </template>
  <AppTabs v-model:value="tab" class="overview-tabs">
   <NTab name="overview"><AppIcon name="chart" />{{ t('workspaces.tabs.overview') }}</NTab>
   <NTab name="planning"><AppIcon name="clock" />{{ t('operations.planning.title') }}</NTab>
  </AppTabs>
  <CulturePlanning v-if="tab === 'planning'" ref="planning" :can-manage="!!canManage" :selection-target="planningSelectionTarget" @open="plantId = $event" @access-lost="fail" />
  <template v-else>
   <Message v-if="error" type="error" closable role="alert">{{ t(error) }}</Message>
   <div class="search-filters">
    <div class="filter-primary">
     <ReferenceSelect v-model="prefs.site" :label="t('insights.site')" :placeholder="t('insights.allSites')" :fetch-page="sitePage" @option="siteName = $event?.name ?? ''" @access-lost="emit('accessLost', $event)" />
     <div class="filter-field">
      <label for="culture-activity-period">{{ t('insights.activity') }}</label>
      <select id="culture-activity-period" v-model="prefs.days" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }">
       <option :value="7">{{ t('insights.days7') }}</option>
       <option :value="30">{{ t('insights.days30') }}</option>
      </select>
     </div>
    </div>
    <ResetFilters @reset="prefs.site = ''; prefs.days = 7" />
   </div>

   <p v-if="loading" role="status" class="insight-help">{{ t('insights.loading') }}</p>
   <div v-else-if="data && !visible" class="resource-empty">
    <AppIcon name="eyeOff" /><span>{{ t('insights.hidden') }}</span>
    <button type="button" class="insight-link" @click="prefs.sections = options.map(option => option.id)">{{ t('insights.showAll') }}</button>
   </div>
   <template v-else-if="data">
    <div v-if="shown('summary')" class="insight-metrics culture-metrics">
     <button type="button" class="insight-metric" @click="emit('open', 'plants')">
      <span><AppIcon name="leaf" />{{ t('insights.active') }}<AppIcon name="arrow" /></span>
      <strong data-testid="culture-active">{{ data.plants.active.toLocaleString(locale) }}</strong>
      <small>{{ t('insights.planned') }} · {{ data.plants.planned.toLocaleString(locale) }}</small>
      <small>{{ t('plants.phases.maturation') }} · {{ (data.plants.byPhase.maturation ?? 0).toLocaleString(locale) }}</small>
     </button>
     <button type="button" class="insight-metric" :class="{ attention: data.plants.due }" @click="tab = 'planning'">
      <span><AppIcon name="clock" />{{ t('insights.due') }}<AppIcon name="arrow" /></span>
      <strong data-testid="culture-due">{{ data.plants.due.toLocaleString(locale) }}</strong>
      <small>{{ t('insights.wateringDue') }} · {{ data.plants.wateringDue.toLocaleString(locale) }}</small>
      <small>{{ t('insights.lifecycleDue') }} · {{ data.plants.lifecycleDue.toLocaleString(locale) }}</small>
     </button>
     <button type="button" class="insight-metric" @click="emit('open', 'catalog')">
      <span><AppIcon name="strain" />{{ t('insights.activeStrains') }}<AppIcon name="arrow" /></span>
      <strong>{{ activeStrains.length.toLocaleString(locale) }}</strong>
      <small>{{ t('insights.topStrain') }} · {{ strains[0]?.name ?? '—' }}</small>
     </button>
     <div class="insight-metric">
      <span><AppIcon name="harvest" />{{ t('insights.harvest') }}</span>
      <strong>{{ Number(data.plants.harvestWeightGrams).toLocaleString(locale) }} <small>g</small></strong>
      <small>{{ t('insights.harvestedPlants', { count: data.plants.harvested }, data.plants.harvested) }}</small>
      <small>{{ t('insights.harvestHelp') }}</small>
     </div>
    </div>

    <div v-if="shown('stages') || shown('strains')" class="culture-pair">
     <section v-if="shown('stages')" class="insight-panel">
      <h3 class="insight-title"><AppIcon name="leaf" />{{ t('insights.stages') }}</h3>
      <InsightChart v-if="phases.length" type="doughnut" :label="t('insights.stages')" :labels="stageLabels" :series="stageSeries" />
      <div v-else class="resource-empty"><AppIcon name="leaf" />{{ t('insights.empty') }}</div>
     </section>
     <section v-if="shown('strains')" class="insight-panel">
      <h3 class="insight-title"><AppIcon name="strain" />{{ t('insights.strains') }}</h3>
      <ol v-if="strains.length" class="strain-list">
       <li v-for="row in strains" :key="row.id">
        <RouterLink :to="{ path: panelPaths.catalog, query: { strain: row.id } }">
         <span>{{ row.name }}</span><strong>{{ row.active.toLocaleString(locale) }}</strong><AppIcon name="arrow" />
        </RouterLink>
        <NProgress type="line" :percentage="100 * row.active / Math.max(data.plants.active, 1)" :height="5" :show-indicator="false"
         color="var(--theme-accent)" rail-color="var(--theme-subtle)" aria-hidden="true" />
       </li>
      </ol>
      <div v-else class="resource-empty"><AppIcon name="strain" />{{ t('insights.empty') }}</div>
      <p v-if="activeStrains.length > strains.length" class="insight-help">{{ t('insights.moreStrains') }}</p>
     </section>
    </div>

    <div v-if="shown('locations') || shown('upcoming')" class="culture-pair">
     <section v-if="shown('locations')" class="insight-panel">
      <h3 class="insight-title"><AppIcon name="location" />{{ t('insights.locations') }}</h3>
      <div v-if="locations.length" class="insight-table-scroll">
       <table class="insight-table" :aria-label="t('insights.locations')">
        <thead><tr>
         <th scope="col">{{ t('insights.location') }}</th>
         <th scope="col">{{ t('insights.activeShort') }}</th>
         <th scope="col">{{ t('insights.planned') }}</th>
         <th scope="col">{{ t('insights.dueShort') }}</th>
        </tr></thead>
        <tbody>
         <tr v-for="row in locations" :key="row.key">
          <td><LocationTrail v-if="row.location" :location="row.location" /><template v-else>{{ t('insights.unassigned') }}</template></td>
          <td><span class="location-figure" aria-hidden="true">{{ t('insights.activeShort') }}</span>{{ row.active.toLocaleString(locale) }}</td>
          <td><span class="location-figure" aria-hidden="true">{{ t('insights.planned') }}</span>{{ row.planned.toLocaleString(locale) }}</td>
          <td><span class="location-figure" aria-hidden="true">{{ t('insights.dueShort') }}</span><NTag v-if="row.due" type="warning">{{ row.due.toLocaleString(locale) }}</NTag><template v-else>0</template></td>
         </tr>
        </tbody>
       </table>
      </div>
      <div v-else class="resource-empty"><AppIcon name="location" />{{ t('insights.empty') }}</div>
      <CollectionPagination v-if="locationLast > 1" :page="locationPage" :last-page="locationLast" :total="data.locations.length" @page="collectionQuery.go($event)" />
      <p v-if="locations.length" class="insight-help">{{ t('insights.attentionHelp') }}</p>
     </section>
     <section v-if="shown('upcoming')" class="insight-panel">
      <h3 class="insight-title"><AppIcon name="calendar" />{{ t('insights.upcoming') }}</h3>
      <ul v-if="upcoming.length" class="upcoming-list">
       <li v-for="plant in upcoming" :key="plant.id">
        <button type="button" @click="plantId = plant.id">
         <span class="upcoming-name"><PlantLabel :plant="plant" v-slot="{ title }"><strong>{{ title }}</strong></PlantLabel><small><PlantPhaseIcon :phase="plant.phase" />{{ phaseLabel(plant.phase, t) }}</small></span>
         <span class="upcoming-time">
          <time :datetime="plant.dueAt">{{ formatDateTime(plant.dueAt, locale) }}</time>
          <NTag v-if="plant.delay" :type="plant.delay.level === 'danger' ? 'error' : 'warning'">
           <AppIcon name="clock" />{{ plant.delay.days ? t('collection.overdueDays', plant.delay.days) : t('collection.overdue') }}
          </NTag>
         </span>
         <AppIcon name="arrow" />
        </button>
        <LocationTrail v-if="plant.location" :location="plant.location" />
       </li>
      </ul>
      <div v-else class="resource-empty"><AppIcon name="calendar" />{{ t('insights.noUpcoming') }}</div>
     </section>
    </div>

    <section v-if="shown('activity')" class="insight-panel activity">
     <h3 class="insight-title"><AppIcon name="report" />{{ t('insights.activity') }} · {{ t(`insights.days${data.days}`) }}</h3>
     <dl class="activity-totals">
      <div v-for="series in activitySeries" :key="series.label"><dt>{{ series.label }}</dt><dd>{{ series.total.toLocaleString(locale) }}</dd></div>
     </dl>
     <InsightChart v-if="activitySeries.some(series => series.total)" type="bar" :label="t('insights.activityHelp', { timezone: instanceDisplaySettings.timezone })"
      :labels="activityLabels" :series="activitySeries" />
     <div v-else class="resource-empty"><AppIcon name="report" />{{ t('insights.noActivity') }}</div>
    </section>
    <p class="insight-stamp"><AppIcon name="clock" />{{ t('insights.updated', { date: formatDateTime(data.generatedAt, locale) }) }}</p>
   </template>
   <ReportExportsDialog v-if="exportOpen && data" :culture="{ siteId: prefs.site, days: prefs.days, sections: [...prefs.sections], siteName: (prefs.site ? siteName || t('insights.site') : t('insights.allSites')) }" @close="exportOpen = false" @access-lost="fail" />
  </template>
  <PlantRegistry v-if="plantId" detail-only :can-manage="!!canManage" :initial-plant-id="plantId" @close="plantId = null; reload()" @access-lost="fail" />
 </Card>
</template>
<style scoped>
.planning-header-selection:empty { display: none; }
.culture-metrics { grid-template-columns: repeat(auto-fit, minmax(min(100%, 11rem), 1fr)); }
.culture-metrics .insight-metric > span { width: 100%; }
.culture-metrics .insight-metric > span svg:last-child:not(:first-child) { margin-inline-start: auto; }
.culture-metrics .insight-metric small { overflow-wrap: anywhere; max-width: 100%; }
.culture-metrics .attention strong { color: var(--theme-warning); }
.culture-pair { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 23rem), 1fr)); gap: var(--ui-content-gap); margin-block: var(--ui-content-gap); }
.culture-pair .insight-help { margin: var(--ui-content-gap) 0 0; font-size: .73rem; }
.strain-list, .upcoming-list { margin: var(--space-2) 0 0; padding: 0; list-style: none; }
.strain-list li { padding-block: var(--space-1); }
.strain-list a, .upcoming-list button {
 display: flex; width: 100%; min-width: 0; align-items: center; gap: var(--ui-control-gap);
 border: none; background: transparent; padding: var(--space-1) 0; color: inherit; font: inherit; font-size: .82rem;
 cursor: pointer; text-align: start; text-decoration: none; overflow-wrap: anywhere;
}
.strain-list a:hover, .upcoming-list button:hover { color: var(--theme-focus); }
.strain-list strong, .upcoming-time { margin-inline-start: auto; font-variant-numeric: tabular-nums; }
.strain-list a > svg, .upcoming-list button > svg { flex: none; width: 1rem; height: 1rem; color: var(--theme-muted); }
.insight-table-scroll { margin-block-start: var(--space-2); container-type: inline-size; }
.location-figure { display: none; }
:global(#workspace-content.workspace-pages .insights-page .insight-table :is(td, th):not(:first-child)) {
 text-align: end; font-variant-numeric: tabular-nums; white-space: nowrap;
}
@container (max-width: 23rem) {
 .insight-table, .insight-table tbody { display: block; }
 .insight-table thead { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
 .insight-table tr { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: var(--space-2); padding-block: var(--space-2); }
 .insight-table tr + tr { border-block-start: 1px solid var(--theme-border); }
 .insight-table td:first-child { grid-column: 1 / -1; }
 :global(#workspace-content.workspace-pages .insights-page .insight-table tr td) { min-width: 0; padding: 0; border: 0; }
 :global(#workspace-content.workspace-pages .insights-page .insight-table tr td:not(:first-child)) { text-align: start; white-space: normal; }
 .location-figure { display: block; color: var(--theme-muted); font-size: .73rem; }
}
.upcoming-list li { padding-block: var(--space-1); }
.upcoming-list li + li { border-block-start: 1px solid var(--theme-border); }
.upcoming-name, .upcoming-time { display: grid; gap: var(--space-1); min-width: 0; }
.upcoming-name small { display: inline-flex; gap: var(--ui-icon-gap); align-items: center; }
.upcoming-name small, .upcoming-time, .upcoming-list .location-trail { color: var(--theme-muted); font-size: .73rem; }
.upcoming-time { max-width: 50%; text-align: end; justify-items: end; }
.activity-totals { display: flex; flex-wrap: wrap; gap: var(--ui-grid-gap); margin: var(--ui-content-gap) 0; font-size: .8rem; }
.activity-totals div { display: flex; align-items: center; gap: var(--ui-icon-gap); }
.activity-totals dt { color: var(--theme-muted); }
.activity-totals dd { font-weight: 650; font-variant-numeric: tabular-nums; margin: 0; }
@media (max-width: 23rem) {
 .overview-tabs :deep(.n-tabs-tab) { padding-inline: var(--space-2); }
}
@media (max-width: 720px) { .culture-metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
