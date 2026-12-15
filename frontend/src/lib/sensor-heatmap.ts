import type { ReportBucket } from '../api/reports';

type Hour = { mean: number; count: number };
export function hourlyRows(buckets: ReportBucket[], timeZone: string) {
 const clock = new Intl.DateTimeFormat('sv-SE', {
  timeZone, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', hourCycle: 'h23',
 });
 const days = new Map<string, { start: Date; hours: (Hour | null)[] }>();
 for (const bucket of buckets) {
  // The API clips the first UTC bucket to the selected window.
  const start = new Date(bucket.startAt);
  start.setUTCMinutes(0, 0, 0);
  const parts = Object.fromEntries(clock.formatToParts(start).map(part => [part.type, part.value]));
  const key = [parts.year, parts.month, parts.day].join('-');
  const hour = Number(parts.hour);
  if (!days.has(key)) days.set(key, { start, hours: Array(24).fill(null) });
  if (!bucket.count || bucket.mean === null) continue;
  const hours = days.get(key)!.hours;
  // A repeated local hour during the fall clock change must include both sample sets.
  const current = hours[hour];
  const count = (current?.count ?? 0) + bucket.count;
  const sum = (current ? current.mean * current.count : 0) + Number(bucket.mean) * bucket.count;
  hours[hour] = { mean: sum / count, count };
 }
 return [...days.values()];
}
