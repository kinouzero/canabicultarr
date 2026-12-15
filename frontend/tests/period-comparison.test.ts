import assert from 'node:assert/strict';
import test from 'node:test';
globalThis.window = { matchMedia: () => ({ matches: false }) } as unknown as Window & typeof globalThis;
const { instanceDisplaySettings } = await import('../src/lib/date-time.ts');
const { comparePeriods, previousWindow } = await import('../src/lib/period-comparison.ts');
import type { SensorReport } from '../src/api/reports.ts';

instanceDisplaySettings.value = { ...instanceDisplaySettings.value, timezone: 'Europe/Paris' };
function report(day: number, values: (number|null)[]) {
 const date = '2026-03-' + day;
 return { sensor: { id: 'one', measurementType: { id: 'temperature', unit: 'C' } },
  window: { from: date+'T00:00:00Z',to:date+'T03:00:00Z',asOf:'2026-04-01T00:00:00Z',groupBy:'hour' },
  buckets: values.map((mean,hour) => ({startAt:date+'T0'+hour+':00:00Z',mean:mean === null ? null : String(mean),count:mean === null ? 0 : 1})) } as SensorReport;
}

test('wall clock alignment keeps missing hours and zeroes through the DST change', () => {
 const current = report(30,[7,8,0]);
 const previous = report(29,[2,6,null,1]);
 assert.equal(previousWindow(current.window),null); // the requested 02:00 start did not exist
 const series = comparePeriods(current,previous,1,false);
 assert.deepEqual(series?.points.map(p => p.previous),[null,6,null]);
 assert.equal(series?.count,1);
 assert.equal(series?.delta,2);
 assert.equal(comparePeriods(current,report(29,[null,null,null]),1,false)?.delta,null);
});

test('windows do not overlap and daily averages use reading counts', () => {
 const current = report(28,[0,8]);
 current.window.to='2026-03-29T00:00:00Z';
 assert.equal(previousWindow(current.window)?.query.date_to,'2026-03-27T23:59:59.999999Z');
 current.buckets[0]!.count = 3;
 const previous=report(27,[1,1]);
 assert.equal(comparePeriods(current,previous,1,true)?.delta,1);
 previous.sensor.measurementType.unit='F';
 assert.equal(comparePeriods(current,previous,1,true),null);
 current.window.to='2026-05-01T00:00:00Z';
 assert.equal(previousWindow(current.window),null);
});
