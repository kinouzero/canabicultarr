import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { PlantMeasurement } from '../src/api/plants';
import { canConfigureChannels, plantDetailReadings, plantSummaryReadings } from '../src/lib/plant-readings.ts';

const missing: PlantMeasurement = { sensorId: 'moisture', sensorName: 'Soil moisture', device: { id: 'probe', name: 'Probe' }, measurementType: { name: 'Moisture', nature: 'substrate_moisture', decimalPlaces: 1 }, value: null, unit: '%', observedAt: null, isEnabled: true, isStale: false };
const zero: PlantMeasurement = { ...missing, sensorId: 'temperature', value: '0', observedAt: '2026-11-18T12:00:00Z' };

test('only managers with linked channels can edit summaries, even before a reading arrives', () => {
 assert.equal(canConfigureChannels({ canManage: false, measurements: [zero] }), false);
 assert.equal(canConfigureChannels({ canManage: true, measurements: [] }), false);
 assert.equal(canConfigureChannels({ canManage: true, measurements: [missing] }), true);
});

test('automatic summaries retain assigned channels before their first measurement and valid zeros', () => {
 assert.deepEqual(plantSummaryReadings({ measurements: [missing, zero], summarySensorIds: null }), [missing, zero]);
});

test('explicit summaries retain selected missing channels and honor an empty selection', () => {
 assert.deepEqual(plantSummaryReadings({ measurements: [missing, zero], summarySensorIds: ['moisture'] }), [missing]);
 assert.deepEqual(plantSummaryReadings({ measurements: [missing, zero], summarySensorIds: [] }), []);
 assert.deepEqual(plantSummaryReadings({ measurements: [], summarySensorIds: null }), []);
});

test('manual order spans devices and skips missing IDs without hiding other readings in details', () => {
 const other = { ...zero, sensorId: 'other', device: { id: 'outside', name: 'Outside' } };
 const plant = { measurements: [missing, zero, other], summarySensorIds: ['other', 'removed', 'moisture'] };
 assert.deepEqual(plantSummaryReadings(plant), [other, missing]);
 assert.deepEqual(plantDetailReadings(plant), [other, missing, zero]);
 assert.deepEqual(plantDetailReadings({ ...plant, summarySensorIds: [] }), plant.measurements);
});
