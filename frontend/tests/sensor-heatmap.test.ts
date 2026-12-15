import { test } from 'node:test';
import assert from 'node:assert/strict';
import { hourlyRows } from '../src/lib/sensor-heatmap.ts';
function bucket(startAt: string, mean: string | null, count = 1) {
 return { startAt, endAt: startAt, mean, count, minimum: mean, maximum: mean };
}

test('hourly heatmaps group by instance date and distinguish zero from missing readings', () => {
 const days = hourlyRows([
  bucket('2026-03-28T22:37:00Z', '0'),
  bucket('2026-03-28T23:00:00Z', null, 0),
  bucket('2026-03-29T01:00:00Z', '17'),
 ], 'Europe/Paris');
 assert.equal(days.length, 2);
 assert.deepEqual(days[0]!.hours[23], { count: 1, mean: 0 });
 assert.equal(days[1]!.hours[0], null);
 assert.equal(days[1]!.hours[2], null);
 assert.equal(days[1]!.hours[3]?.mean, 17);
});

test('a repeated local hour is weighted by the number of readings in each UTC bucket', () => {
 const days = hourlyRows([
  bucket('2026-10-25T00:00:00Z', '10', 3),
  bucket('2026-10-25T01:00:00Z', '14'),
 ], 'Europe/Paris');
 assert.deepEqual(days[0]!.hours[2], { count: 4, mean: 11 });
});
