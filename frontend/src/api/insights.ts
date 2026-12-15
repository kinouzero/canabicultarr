import { apiRequest } from './auth';
import type { Page, LocationContext } from './types';
import type { Sensor } from './sensors';
import type { Measurement, MeasurementPage } from './measurements';
import type { PlantPhase } from './plants';
export type ReadingStatus = MeasurementPage['summary']['status'];
export interface MeasurementOverview extends Page<{ sensor: Sensor; latest: Measurement | null; status: ReadingStatus }> { summary: Record<ReadingStatus | 'total', number>; generatedAt: string }
export interface CultureOverview {
 generatedAt: string; days: number;
 plants: { total: number; active: number; planned: number; archived: number; wateringDue: number; lifecycleDue: number; due: number; harvested: number; harvestWeightGrams: string; byPhase: Record<PlantPhase, number> };
 locations: { key: string; location: LocationContext | null; active: number; planned: number; due: number }[];
 strains: { id: string; name: string; active: number; harvested: number; harvestWeightGrams: string }[];
 upcoming: { id: string; name: string; phase: PlantPhase; dueAt: string; location: LocationContext | null }[];
 activity: { day: string; waterings: number; maintenance: number; transitions: number }[];
}
export interface PlanningTask {
 id: string; name: string; phase: PlantPhase; kind: 'lifecycle' | 'watering' | 'maintenance'; dueAt: string; location: LocationContext | null;
 eventStage?: { id: PlantPhase; name: string | null } | null;
 eventId?: string | null; eventKind?: string | null; canManage?: boolean; withProducts?: boolean | null;
 action: { id: string; name: string; icon: string } | null;
}
export interface PlanningPage extends Page<PlanningTask> { asOf: string; calendar?: PlanningCalendarCell[] }
export interface PlanningCalendarCell { day: string; kind: PlanningTask['kind']; completed: boolean; count: number }
export const planningPreviewSize = 5;
export function planningCellKey(cell: PlanningCalendarCell) { return `${cell.day}:${cell.kind}:${cell.completed}`; }
export interface PlanningPreview { page: PlanningPage | null; pending: boolean; failed: boolean }
export interface PlanningRange { from: string; days: number; timezone: string }
type PlanningLocation = Pick<LocationContext, 'type' | 'id'>;
function planningQuery(days: number, kind: PlanningTask['kind'] | 'all', location: PlanningLocation | null, range?: PlanningRange) {
 const query = new URLSearchParams({ days: String(days), kind });
 if (location) { query.set('location_kind', location.type); query.set('location_id', location.id); }
 if (range) { query.set('from', range.from); query.set('range_days', String(range.days)); query.set('timezone', range.timezone); }
 return query;
}
export const insightsApi = {
 planning: (days: number, kind: PlanningTask['kind'] | 'all', location: PlanningLocation | null, page: number, pageSize: number, range?: PlanningRange, options: { completed?: boolean; includeCalendar?: boolean } = {}) => {
  const query = planningQuery(days, kind, location, range);
  query.set('page', String(page));
  query.set('per_page', String(pageSize));
  if (options.completed !== undefined) query.set('completed', options.completed ? '1' : '0');
  if (options.includeCalendar) query.set('include_calendar', '1');
  return apiRequest<PlanningPage>(`culture/planning?${query}`, undefined, { raw: true });
 },
 calendar: (kind: PlanningTask['kind'] | 'all', location: PlanningLocation | null, range: PlanningRange) =>
  apiRequest<PlanningCalendarCell[]>(`culture/planning/calendar?${planningQuery(7, kind, location, range)}`),
 measurements: (filters: Record<string, string>, ids: string[]) => { const query = new URLSearchParams(filters); ids.forEach(id => query.append('sensor_ids[]', id)); return apiRequest<MeasurementOverview>(`measurements/overview?${query}`, undefined, { raw: true }); },
 culture: (site: string, days: number) => apiRequest<CultureOverview>(`culture/overview?${new URLSearchParams({ ...(site ? { site_id: site } : {}), days: String(days) })}`),
};
