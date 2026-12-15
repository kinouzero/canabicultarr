<script setup lang="ts">
import { instanceDisplaySettings } from '../../lib/date-time';
import { useRowSelection } from '../../lib/row-selection';
import { computed, onMounted, onScopeDispose, reactive, ref } from 'vue';
import { NButton, NButtonGroup } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import AppIcon from '../../components/AppIcon.vue';
import CollectionSelectAllButton from '../../components/CollectionSelectAllButton.vue';
import CollectionPagination from '../../components/CollectionPagination.vue';
import ListActionButton from '../../components/ListActionButton.vue';
import LocationSelect from '../../components/LocationSelect.vue';
import Message from '../../components/AppMessage.vue';
import PlanningCalendar from '../../components/PlanningCalendar.vue';
import PlanningTaskList from '../../components/PlanningTaskList.vue';
import PlantBatchActions from '../../components/PlantBatchActions.vue';
import ResetFilters from '../../components/ResetFilters.vue';
import { ApiError } from '../../api/auth';
import { insightsApi, planningCellKey, planningPreviewSize, type PlanningCalendarCell, type PlanningPage, type PlanningPreview, type PlanningRange, type PlanningTask } from '../../api/insights';
import { locationsApi } from '../../api/locations';
import type { LocationContext } from '../../api/types';
import { useCollectionPageSize } from '../../lib/collection-page-size';
import { useOperationsMessages } from '../../lib/operations-messages';
import { queryField, useCollectionQuery } from '../../lib/collection-query';
import { useSubjectQuery } from '../../lib/subject-query';
import { locationIcons, locationLabel } from '../../lib/location';
import { asPlanningDate, localPlanningDay, shiftPlanningDay, shiftPlanningMonth, weekStart } from '../../lib/planning-dates';
import { cultureTabs } from '../../tab-paths';

const props = defineProps<{ canManage: boolean; selectionTarget?: HTMLElement | null; dashboardSiteId?: string }>();
const emit = defineEmits<{ open: [id: string]; accessLost: [cause: ApiError] }>();
const { t, locale } = useI18n();
useOperationsMessages();
const pageSize = useCollectionPageSize('culture-planning');
const days = ref(7);
const periods = [1, 7, 14, 30];
const kinds = ['all', 'lifecycle', 'watering'] as const;
const kind = ref<typeof kinds[number]>('all');
const views = ['list', 'week', 'calendar'] as const;
const view = ref<typeof views[number]>(props.dashboardSiteId ? 'calendar' : 'list');
const viewIcons = { list: 'table', week: 'layoutGrid', calendar: 'calendar' };
const initialDay = localPlanningDay(new Date());
const anchor = ref('');
const chosen = ref('');
const location = ref<LocationContext | null>(null);
const subject = useSubjectQuery(location, async (type, id) => (await locationsApi.context(type, id)).context);
const planningLocation = computed(() => props.dashboardSiteId ? { type: 'site' as const, id: props.dashboardSiteId } : location.value);
const result = ref<PlanningPage | null>(null);
const calendar = ref<PlanningCalendarCell[]>([]);
const details = reactive<Record<string, PlanningPreview>>({});
const loading = ref(false);
const error = ref(false);
const { selected, selectedIds, select: toggle, selectMany } = useRowSelection();
const timezone = instanceDisplaySettings.value.timezone;
let calendarKey = '';
let request = 0;
let detailVersion = 0;

function validDay(day: string) {
 return /^\d{4}-\d{2}-\d{2}$/.test(day) && Number.isFinite(+asPlanningDate(day)) && asPlanningDate(day).toISOString().slice(0, 10) === day;
}

const today = computed(() => result.value ? localPlanningDay(new Date(result.value.asOf)) : initialDay);
const focusDay = computed(() => validDay(anchor.value) ? anchor.value : initialDay);
const month = computed(() => focusDay.value.slice(0, 7));
const monthStart = computed(() => weekStart(`${month.value}-01`));
const week = computed(() => Array.from({ length: 7 }, (_, index) => shiftPlanningDay(weekStart(focusDay.value), index)));
const selectedDay = computed(() => validDay(chosen.value) ? chosen.value : '');
const rows = computed(() => result.value?.data ?? []);
const editablePlants = computed(() => [...new Map(rows.value.filter(task => task.canManage && !task.eventId)
 .map(task => [task.id, { id: task.id, name: task.name, canManage: true }])).values()]);
const dayFormatter = computed(() => new Intl.DateTimeFormat(locale.value, { dateStyle: 'full', timeZone: 'UTC' }));
const weekDayFormatter = computed(() => new Intl.DateTimeFormat(locale.value, { weekday: 'short', day: 'numeric', month: 'short', timeZone: 'UTC' }));
const weekdayFormatter = computed(() => new Intl.DateTimeFormat(locale.value, { weekday: 'short', timeZone: 'UTC' }));
const monthFormatter = computed(() => new Intl.DateTimeFormat(locale.value, { month: 'long', year: 'numeric', timeZone: 'UTC' }));
function dayOf(task: PlanningTask) { return localPlanningDay(new Date(task.dueAt)); }
function placeOf(task: PlanningTask) { return task.location ? `${task.location.type}:${task.location.id}` : ''; }
function placeDetails(task: PlanningTask) {
 return { label: task.location ? locationLabel(task.location) : t('insights.unassigned'), icon: task.location ? locationIcons[task.location.type] : 'location', tasks: [] as PlanningTask[] };
}
type Place = ReturnType<typeof placeDetails>;

const groups = computed(() => {
 const sections = new Map<string, { key: string; label: string; locations: Map<string, Place> }>();
 for (const task of rows.value) {
  const day = dayOf(task);
  const key = view.value === 'calendar' ? day : day < today.value ? 'overdue' : day === today.value ? 'today' : day;
  if (!sections.has(key)) {
   const label = key === 'today' || key === 'overdue' ? t(`operations.planning.${key}`) : dayFormatter.value.format(asPlanningDate(day));
   sections.set(key, { key, label, locations: new Map() });
  }
  const locations = sections.get(key)!.locations;
  const place = placeOf(task);
  if (!locations.has(place)) locations.set(place, placeDetails(task));
  locations.get(place)!.tasks.push(task);
 }
 return [...sections.values()];
});

const weekPlaces = computed(() => {
 const places = new Map<string, Place & { days: Map<string, PlanningTask[]> }>();
 for (const task of rows.value) {
  const key = placeOf(task);
  const day = dayOf(task);
  if (!places.has(key)) places.set(key, { ...placeDetails(task), days: new Map() });
  const place = places.get(key)!;
  place.tasks.push(task);
  const dates = place.days;
  if (!dates.has(day)) dates.set(day, []);
  dates.get(day)!.push(task);
 }
 return [...places.entries()].map(([key, { days, ...place }]) => ({
  key, ...place, dates: [...days.entries()].map(([day, tasks]) => ({ day, tasks })),
 }));
});

const weekTotals = computed(() => {
 const totals = new Map(week.value.map(day => [day, { day, expected: 0, completed: 0 }]));
 for (const cell of calendar.value) {
  const total = totals.get(cell.day);
  if (total) total[cell.completed ? 'completed' : 'expected'] += cell.count;
 }
 return [...totals.values()];
});

function selectable(tasks: PlanningTask[]) { return [...new Set(tasks.filter(task => task.canManage).map(task => task.id))]; }
function placeSelected(tasks: PlanningTask[]) {
 const ids = selectable(tasks);
 return ids.length > 0 && ids.every(id => selectedIds.value.has(id));
}
function selectPlace(tasks: PlanningTask[]) {
 const enabled = !placeSelected(tasks);
 selectMany(selectable(tasks), enabled);
}
function move(direction: number) {
 anchor.value = view.value === 'calendar' ? shiftPlanningMonth(focusDay.value, direction) : shiftPlanningDay(focusDay.value, direction * 7);
 chosen.value = '';
}
function selectDay(day: string) {
 selected.value = [];
 if (selectedDay.value === day) { chosen.value = ''; return; }
 if (!day.startsWith(month.value)) anchor.value = day;
 chosen.value = day;
}
function fail(cause: unknown) {
 error.value = true;
 if (cause instanceof ApiError && [401, 403].includes(cause.status)) emit('accessLost', cause);
}

async function load(page: number) {
 const current = ++request;
 loading.value = true;
 error.value = false;
 try {
  if (!await subject.resolve() || current !== request) return;
  const scope = planningLocation.value;
  const cellRange: PlanningRange | undefined = view.value === 'week' ? { from: week.value[0]!, days: 7, timezone }
   : view.value === 'calendar' ? { from: monthStart.value, days: 42, timezone } : undefined;
  const singleDay = view.value === 'calendar' && !!selectedDay.value;
  const range = singleDay ? { from: selectedDay.value, days: 1, timezone } : cellRange;
  const wantedKey = JSON.stringify([cellRange, kind.value, scope?.type, scope?.id]);
  const needsCalendar = cellRange && calendarKey !== wantedKey;
  if (needsCalendar) { calendarKey = ''; calendar.value = []; clearDetails(); }
  // Only a deep link to one day needs totals for a different range than the page.
  const [data, monthCells] = await Promise.all([
   insightsApi.planning(days.value, kind.value, scope, page, pageSize.value, range, { includeCalendar: needsCalendar && !singleDay }),
   needsCalendar && singleDay ? insightsApi.calendar(kind.value, scope, cellRange) : null,
  ]);
  if (current !== request) return;
  const cells = data.calendar ?? monthCells;
  if (cells) {
   calendar.value = cells;
   calendarKey = wantedKey;
  }
  if (page > data.meta.last_page) { void collection.go(data.meta.last_page); return; }
  result.value = data;
 } catch (cause) {
  if (current === request) {
   result.value = null;
   fail(cause);
  }
 } finally {
  if (current === request) loading.value = false;
 }
}

function clearDetails() {
 detailVersion++;
 for (const key of Object.keys(details)) delete details[key];
}
async function inspect(cell: PlanningCalendarCell, more = false) {
 const key = planningCellKey(cell);
 const previous = details[key]?.page ?? null;
 if (details[key]?.pending || (previous && (!more || previous.meta.current_page >= previous.meta.last_page))) return;
 const version = detailVersion;
 const page = (previous?.meta.current_page ?? 0) + 1;
 details[key] = { page: previous, pending: true, failed: false };
 try {
  const data = await insightsApi.planning(7, cell.kind, planningLocation.value, page, planningPreviewSize, { from: cell.day, days: 1, timezone }, { completed: cell.completed });
  if (version === detailVersion) details[key] = { page: { ...data, data: [...(previous?.data ?? []), ...data.data] }, pending: false, failed: false };
 } catch {
  if (version === detailVersion) details[key] = { page: previous, pending: false, failed: true };
 }
}

const collection = useCollectionQuery({
 paths: [props.dashboardSiteId ? '/' : cultureTabs.planning], prefix: props.dashboardSiteId ? 'calendar.' : 'plan.', pageSize,
 fields: {
  ...(props.dashboardSiteId ? {} : { ...subject.fields, days: queryField.integer(days, periods), view: queryField.choice(view, views) }),
  kind: queryField.choice(kind, kinds), date: queryField.text(anchor, 10), day: queryField.text(chosen, 10),
 },
 load,
});
function reload() { calendarKey = ''; return load(collection.page.value); }
defineExpose({ loading, reload });
onMounted(reload);
onScopeDispose(() => { request++; clearDetails(); });
</script>

<template>
 <section class="operations-panel" data-testid="culture-planning">
  <Message v-if="error" type="error" closable role="alert">{{ t('auth.errors.requestFailed') }}</Message>
  <div class="planning-toolbar">
   <NButtonGroup v-if="!dashboardSiteId" :aria-label="t('operations.planning.view')" role="group">
    <NButton v-for="option in views" :key="option" :type="view === option ? 'primary' : 'default'" :aria-pressed="view === option" size="small" @click="view = option">
     <template #icon><AppIcon :name="viewIcons[option]" /></template>{{ t(`operations.planning.${option}`) }}
    </NButton>
   </NButtonGroup>
   <div v-if="view !== 'list'" class="planning-period">
    <ListActionButton icon="arrowLeft" :label="t(view === 'week' ? 'operations.planning.previousWeek' : 'operations.planning.previousMonth')" @click="move(-1)" />
    <strong>{{ view === 'calendar' ? monthFormatter.format(asPlanningDate(focusDay)) : `${weekDayFormatter.format(asPlanningDate(week[0]!))} – ${weekDayFormatter.format(asPlanningDate(week[6]!))}` }}</strong>
    <ListActionButton icon="arrow" :label="t(view === 'week' ? 'operations.planning.nextWeek' : 'operations.planning.nextMonth')" @click="move(1)" />
    <NButton size="small" @click="anchor = ''; chosen = ''"><template #icon><AppIcon name="calendar" /></template>{{ t('operations.planning.today') }}</NButton>
   </div>
  </div>
  <div class="search-filters">
   <div class="filter-secondary">
    <div v-if="!dashboardSiteId" class="filter-field">
     <label for="planning-location">{{ t('operations.location') }}</label>
     <LocationSelect id="planning-location" v-model="location" :label="t('operations.location')" :empty-label="t('operations.planning.allLocations')" @access-lost="fail" />
    </div>
    <div v-if="view === 'list'" class="filter-field">
     <label for="planning-period">{{ t('operations.period') }}</label>
     <select id="planning-period" v-model="days" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }"><option v-for="period in periods" :key="period" :value="period">{{ t('operations.planning.nextDays', period) }}</option></select>
    </div>
    <div class="filter-field">
     <label for="planning-kind">{{ t('operations.planning.action') }}</label>
     <select id="planning-kind" v-model="kind" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }"><option v-for="option in kinds" :key="option" :value="option">{{ t(`operations.planning.${option}`) }}</option></select>
    </div>
   </div>
   <ResetFilters @reset="days = 7; kind = 'all'; chosen = ''; subject.clear()" />
  </div>
  <PlantBatchActions v-if="canManage" v-model="selected" care-only :plants="editablePlants" :disabled="loading"
   :selection-target="selectionTarget" @changed="reload" @access-lost="fail" />
  <PlanningCalendar v-if="view === 'calendar' && (result || calendar.length)" :first-day="monthStart" :month="month" :today="today" :selected-day="selectedDay"
   :cells="calendar" :details="details" @select="selectDay" @inspect="inspect" @more="inspect($event, true)" />
  <p v-if="loading" role="status">{{ t('insights.loading') }}</p>
  <template v-else-if="result">
   <h3 v-if="view === 'calendar'">{{ selectedDay ? dayFormatter.format(asPlanningDate(selectedDay)) : t('operations.planning.calendarActions') }}</h3>
   <div v-if="view === 'week'" class="week-board" data-testid="planning-week">
    <ol class="week-summary" :aria-label="t('operations.planning.weekSummary')">
     <li v-for="{ day, expected, completed } in weekTotals" :key="day" :class="{ 'week-today': day === today }">
      <time :datetime="day" :aria-current="day === today ? 'date' : undefined" :aria-label="dayFormatter.format(asPlanningDate(day))"><span>{{ weekdayFormatter.format(asPlanningDate(day)) }}</span><strong>{{ Number(day.slice(-2)) }}</strong></time>
      <span class="week-counts">
       <span v-if="expected || !completed" class="week-count" :class="{ 'week-count-empty': !expected }" :aria-label="t('operations.planning.weekExpected', expected)"><AppIcon v-if="expected" name="clock" />{{ expected }}</span>
       <span v-if="completed" class="week-count week-count-completed" :aria-label="t('operations.planning.weekCompleted', completed)"><AppIcon name="check" />{{ completed }}</span>
      </span>
     </li>
    </ol>
    <div v-if="!rows.length" class="resource-empty"><AppIcon name="clock" /><p>{{ t('operations.planning.empty') }}</p></div>
    <section v-for="place in weekPlaces" :key="place.key" class="operations-section insight-panel week-location">
     <div class="planning-location-heading week-location-heading">
      <h3><span class="week-location-icon"><AppIcon :name="place.icon" /></span>{{ place.label }}</h3>
      <span class="week-location-count">{{ t('operations.planning.actionCount', place.tasks.length) }}</span>
      <CollectionSelectAllButton v-if="canManage && selectable(place.tasks).length" :label="t('operations.planning.selectPlace', { name: place.label })" :pressed="placeSelected(place.tasks)" @toggle="selectPlace(place.tasks)" />
     </div>
     <div class="week-days">
      <section v-for="{ day, tasks } in place.dates" :key="day" class="week-day" :class="{ 'week-today': day === today }">
       <h4><time :datetime="day">{{ weekDayFormatter.format(asPlanningDate(day)) }}</time></h4>
       <PlanningTaskList layout="week" :tasks="tasks" :selected="selected" :selectable="canManage"
        @open="emit('open', $event)" @select="toggle" />
      </section>
     </div>
    </section>
   </div>
   <div v-else-if="!rows.length" class="resource-empty"><AppIcon name="clock" /><p>{{ t('operations.planning.empty') }}</p></div>
   <section v-for="group in view === 'week' ? [] : groups" :key="group.key" class="operations-section">
    <h3 v-if="view === 'list' || !selectedDay"><AppIcon :name="group.key === 'overdue' ? 'warning' : 'clock'" />{{ group.label }}</h3>
    <div v-for="[key, place] in group.locations" :key="key" class="insight-panel">
     <div class="planning-location-heading">
      <h4><AppIcon :name="place.icon" />{{ place.label }}</h4>
      <CollectionSelectAllButton v-if="canManage && selectable(place.tasks).length" :label="t('operations.planning.selectPlace', { name: place.label })" :pressed="placeSelected(place.tasks)" @toggle="selectPlace(place.tasks)" />
     </div>
     <PlanningTaskList :tasks="place.tasks" :selected="selected" :selectable="canManage" @open="emit('open', $event)" @select="toggle" />
    </div>
   </section>
   <CollectionPagination v-model:page-size="pageSize" :page="result.meta.current_page" :last-page="result.meta.last_page" :total="result.meta.total" :label="t('operations.planning.title')" @page="collection.go" />
  </template>
 </section>
</template>

<style scoped>
.planning-toolbar, .planning-period { display: flex; flex-wrap: wrap; align-items: center; gap: var(--ui-control-gap); }
.planning-period { margin-inline-start: auto; }
.planning-toolbar { --planning-control-size: 2.15rem; --list-action-size: var(--planning-control-size); }
.planning-toolbar :deep(.n-button) { block-size: var(--planning-control-size); min-block-size: var(--planning-control-size); }
.planning-location-heading { display: flex; align-items: center; justify-content: space-between; gap: var(--ui-control-gap); }
.planning-location-heading :is(h3, h4) { min-width: 0; overflow-wrap: anywhere; }
.planning-location-heading svg { inline-size: 1rem; block-size: 1rem; flex-shrink: 0; }
@media (max-width: 700px) { .planning-toolbar { --planning-control-size: 2.5rem; } }
.week-board, .week-days { display: grid; gap: var(--ui-content-gap); min-width: 0; }
.week-summary { display: grid; grid-template-columns: repeat(7, minmax(0, 1fr)); gap: var(--space-1); padding: 0; margin: 0; list-style: none; }
.week-summary li { display: grid; align-content: space-between; justify-items: center; gap: var(--space-1); min-width: 0; padding: var(--space-2) var(--space-1); background: var(--theme-subtle); border: 1px solid var(--theme-border); border-radius: .65rem; }
.week-summary .week-today { border-color: var(--theme-focus); background: color-mix(in srgb, var(--theme-focus) 14%, var(--theme-subtle)); }
.week-summary time { display: grid; justify-items: center; font-size: .75rem; color: var(--theme-muted); }
.week-summary time strong { color: var(--theme-text); font-size: 1.15rem; line-height: 1.2; }
.week-counts { display: flex; justify-content: center; flex-wrap: wrap; gap: var(--space-0-5) var(--space-2); }
.week-count { display: inline-flex; align-items: center; gap: var(--space-0-5); color: var(--theme-warning); font-size: .7rem; font-variant-numeric: tabular-nums; }
.week-count svg { width: .75rem; height: .75rem; }
.week-count-completed { color: var(--theme-success); }
.week-count-empty { color: var(--theme-muted); }
.week-location-heading h3 { margin-inline-end: auto; }
.week-location-icon { display: grid; flex-shrink: 0; place-items: center; width: 2rem; height: 2rem; border-radius: .55rem; background: var(--theme-subtle); color: var(--theme-accent); }
.week-location-count { color: var(--theme-muted); font-size: .75rem; }
.week-day { display: grid; grid-template-columns: minmax(6.5rem, 9rem) minmax(0, 1fr); align-items: start; gap: var(--space-2) var(--ui-content-gap); padding-block-start: var(--ui-content-gap); border-block-start: 1px solid var(--theme-border); }
.week-day h4 { padding: var(--space-1) var(--space-2); color: var(--theme-muted); }
.week-day.week-today h4 { justify-self: start; color: var(--theme-accent); background: var(--theme-subtle); border-radius: .5rem; }
@media (max-width: 600px) {
 .week-day { grid-template-columns: minmax(0, 1fr); }
 .week-summary li { padding-inline: var(--space-0-5); }
 .week-counts { gap: var(--space-0-5) var(--space-1); }
 .week-count { font-size: .625rem; }
}
</style>
