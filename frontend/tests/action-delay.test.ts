import assert from 'node:assert/strict';
import { test } from 'node:test';
import { actionDelay } from '../src/lib/action-delay.ts';

test('alert urgency increases only after three full days past the deadline', () => {
 const deadline = '2026-03-27T13:00:00+01:00';
 assert.deepEqual(actionDelay(deadline, Date.parse('2026-03-30T13:59:59.999+02:00')), { days: 2, level: 'warning' });
 assert.deepEqual(actionDelay(deadline, Date.parse('2026-03-30T14:00:00+02:00')), { days: 3, level: 'danger' });
});

test('early sensor warnings and unknown deadlines never invent late days', () => {
 const now = Date.parse('2026-04-04T10:00:00Z');
 for (const dueAt of ['2026-04-05T10:00:00Z', null, undefined, 'invalid']) {
  assert.deepEqual(actionDelay(dueAt, now), { days: 0, level: 'warning' });
 }
});
