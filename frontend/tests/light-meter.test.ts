import assert from 'node:assert/strict';
import { test } from 'node:test';
import { ambientReading, estimatePpfd } from '../src/lib/light-meter.ts';

test('a zero sensor reading is valid but cannot be used to calibrate PPFD', () => {
 assert.equal(ambientReading(0), 0);
 assert.equal(ambientReading(100), 100);
 const reference = { lux: 100, ppfd: 10 };
 assert.equal(estimatePpfd(50, reference), 5);
 assert.equal(estimatePpfd(0, reference), 0);
 assert.equal(estimatePpfd(50, { ...reference, lux: 0 }), null);
 for (const invalid of [null, -1, NaN, Infinity]) {
  assert.equal(ambientReading(invalid), null);
  assert.equal(estimatePpfd(invalid, reference), null);
 }
});

test('PPFD requires a valid positive reference from both instruments', () => {
 assert.equal(estimatePpfd(100, null), null);
 for (const invalid of [0, -1, NaN, Infinity]) {
  assert.equal(estimatePpfd(100, { ppfd: invalid, lux: 150 }), null);
  assert.equal(estimatePpfd(100, { ppfd: 10, lux: invalid }), null);
 }
 assert.equal(estimatePpfd(100, { ppfd: Number.MAX_VALUE, lux: 1 }), null);
});
