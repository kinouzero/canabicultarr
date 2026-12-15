import { computed, reactive, ref, toRef, type Ref } from 'vue';
import { useRoute } from 'vue-router';
import { dashboardSorts, type DashboardFilters } from '../api/plants';
import { useCollectionSort } from './collection-sorting';
import { queryField, useCollectionQuery, type QueryField } from './collection-query';
import { useInsightPreferences } from './insight-preferences';

const sections = ['summary', 'filters', 'locations'] as const;
type DashboardSection = typeof sections[number];

export function useDashboardLayout() {
 const layout = useInsightPreferences('layout:dashboard', {
  order: [] as string[], hidden: [] as string[], compact: false, channels: true,
 });
 const order = computed(() => {
  const known = layout.order.filter((id): id is DashboardSection => sections.some(section => section === id));
  return [...new Set([...known, ...sections])];
 });
 const visible = computed(() => {
  const shown = order.value.filter(id => !layout.hidden.includes(id));
  return shown.length ? shown : order.value;
 });
 function move(index: number, direction: number) {
  const next = [...order.value];
  const target = index + direction;
  if (!next[index] || !next[target]) return;
  const [section] = next.splice(index, 1);
  next.splice(target, 0, section!);
  layout.order = next;
 }
 function toggle(id: DashboardSection, enabled: boolean) {
  if (!enabled && visible.value.length === 1) return;
  layout.hidden = sections.filter(section => section === id ? !enabled : !visible.value.includes(section));
 }
 function reset() {
  layout.order = []; layout.hidden = []; layout.compact = false; layout.channels = true;
 }
 return { layout, order, visible, move, toggle, reset };
}

const defaults: DashboardFilters = { status: 'active', phase: '', strainId: '', dueOnly: false, sort: 'name_asc' };
export function useDashboardFilters(initialSite: string | null, mode: Ref<'cards' | 'planning'>, load: () => unknown) {
 const route = useRoute();
 const filterDefaults = { site: '', status: 'active', phase: '', strain: '', due: false };
 const saved = useInsightPreferences('layout:dashboard', filterDefaults);
 const sort = useCollectionSort('dashboard', dashboardSorts);
 const validId = (id: string) => /^[A-Za-z0-9_-]{1,64}$/.test(id) ? id : '';
 const initial = { ...saved, sort: sort.value };
 const querySite = ref(initialSite || validId(initial.site));
 const filters = reactive({ ...defaults });

 // A filtered link describes the whole search. Neither opening it nor using Back changes the saved choices.
 const linked = () => ['status', 'phase', 'strain', 'due', 'sort'].some(key => key in route.query);
 function remembered(field: QueryField, fallback: () => string): QueryField {
  return { ...field, restore: value => field.restore(linked() ? value : fallback()) };
 }
 const collectionQuery = useCollectionQuery({ paths: ['/'], page: false, fields: {
  mode: queryField.choice(mode, ['cards', 'planning']), site: queryField.identifier(querySite),
  status: remembered(queryField.choice(toRef(filters, 'status'), ['active', 'planned']), () => initial.status),
  phase: remembered(queryField.identifier(toRef(filters, 'phase')), () => validId(initial.phase)),
  strain: remembered(queryField.identifier(toRef(filters, 'strainId')), () => initial.site === querySite.value ? validId(initial.strain) : ''),
  due: remembered(queryField.boolean(toRef(filters, 'dueOnly')), () => String(initial.due)),
  sort: remembered(queryField.choice(toRef(filters, 'sort'), dashboardSorts), () => initial.sort),
 }, load });
 function rememberFilters() {
  saved.site = querySite.value; saved.status = filters.status; saved.phase = filters.phase;
  saved.strain = filters.strainId; saved.due = filters.dueOnly; sort.value = filters.sort;
 }
 function resetFilters() { Object.assign(filters, defaults); rememberFilters(); }
 return { querySite, filters, collectionQuery, rememberFilters, resetFilters, linked };
}
