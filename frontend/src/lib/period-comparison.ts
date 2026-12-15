import type { SensorReport } from '../api/reports';
import { instanceDate, instanceDateInput } from './date-time.ts';

const day = 86400000;
function localClock(at: string) {
 return Date.parse(instanceDateInput(new Date(at)) + 'Z');
}

export function previousWindow(window: SensorReport['window']) {
 const start = Date.parse(window.from), end = Date.parse(window.to);
 if (!(end > start) || end - start > 31 * day) return null;
 // Keep the same local time, including on the other side of a DST change.
 const days = Math.max(1,Math.ceil(Math.min(end-start,localClock(window.to)-localClock(window.from)) / day));
 const from = instanceDate(new Date(localClock(window.from)-days*day).toISOString().slice(0,-1));
 const to = instanceDate(new Date(localClock(window.to)-days*day).toISOString().slice(0,-1));
 if (!Number.isFinite(+from) || !Number.isFinite(+to)) return null;
 // The report endpoint includes both bounds. Never count the shared endpoint twice.
 const stop = Math.min(+to,start);
 if (stop <= +from || stop - +from > 31 * day) return null;
 return { days, query: { date_from: from.toISOString(), date_to: stop === start
  ? new Date(stop - 1).toISOString().slice(0,-1) + '999Z' : to.toISOString(), group_by: 'hour', as_of: window.asOf } };
}

function slots(report: SensorReport, shift: number, daily: boolean) {
 const result = new Map<string,{ at: string; sum: number; count: number }>();
 for (const bucket of report.buckets) {
  const local = new Date(localClock(bucket.startAt) + shift*day).toISOString();
  let key = local.slice(0,daily ? 10 : 13);
  // Repeated hours on a fall-back day are distinct observations.
  if (!daily && result.has(key)) key += '#2';
  const slot = result.get(key) ?? { at: bucket.startAt, sum: 0, count: 0 };
  if (bucket.count > 0 && bucket.mean !== null && Number.isFinite(Number(bucket.mean))) {
   slot.count += bucket.count;
   slot.sum += Number(bucket.mean) * bucket.count;
  }
  result.set(key,slot);
 }
 return result;
}

export function comparePeriods(current: SensorReport, previous: SensorReport, days: number, daily: boolean) {
 if (current.sensor.id !== previous.sensor.id || current.sensor.measurementType.unit !== previous.sensor.measurementType.unit
  || current.sensor.measurementType.id !== previous.sensor.measurementType.id
  || [current,previous].some(r => r.buckets.length > 745 || r.window.groupBy !== 'hour')) return null;
 const baseline = slots(previous,days,daily);
 const points = Array.from(slots(current,0,daily), ([key,slot]) => {
  const match = baseline.get(key);
  return { at: slot.at, value: slot.count ? slot.sum / slot.count : null, previous: match?.count ? match.sum / match.count : null };
 });
 const changes = points.flatMap(p => p.value === null || p.previous === null ? [] : [p.value - p.previous]);
 return { points, count: changes.length, delta: changes.length ? changes.reduce((a,b) => a+b,0)/changes.length : null };
}
