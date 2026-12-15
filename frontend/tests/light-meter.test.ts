import assert from 'node:assert/strict';
import { test } from 'node:test';
import { ambientReading, cameraReading, estimateLight } from '../src/lib/light-meter.ts';

function frame(gray: number) {
 const width = 100, height = 75;
 const data = new Uint8ClampedArray(width * height * 4).fill(255);
 for (let y = 27; y < 47; y++) {
  for (let x = 40; x < 60; x++) data.set([gray, gray, gray, 255], 4 * (y * width + x));
 }
 return { data, width, height };
}

test('direct readings accept zero lux but never calibrate against darkness', () => {
 const reading = ambientReading(100)!;
 assert.equal(reading.level, 100);
 assert.equal(estimateLight(ambientReading(50), { reading, value: 10 }), 5);
 assert.equal(estimateLight(ambientReading(0), { reading, value: 10 }), 0);
 assert.equal(estimateLight(reading, { reading: ambientReading(0)!, value: 10 }), null);
 for (const invalid of [null, -1, NaN, Infinity]) assert.equal(ambientReading(invalid), null);
});

test('the live reading only samples the center square in linear light', () => {
 const reading = cameraReading(frame(128));
 assert.ok(Math.abs(reading.level - .21586) < .00001);
 const dim = cameraReading(frame(64));
 assert.ok(Math.abs(estimateLight(dim, { reading, value: 1000 })! - 237.51) < .01);
 assert.equal(estimateLight(dim), null);
 for (const value of [0, -1, NaN, Infinity]) assert.equal(estimateLight(dim, { reading, value }), null);
});

test('exposure compensation requires both camera settings and a matching reference', () => {
 const image = frame(128);
 const reading = cameraReading(image, { iso: 100, exposureTime: 50 });
 const current = cameraReading(image, { iso: 200, exposureTime: 100 });
 const reference = { reading, value: 800 };
 assert.equal(estimateLight(current, reference), 200);
 assert.equal(estimateLight(cameraReading(image, { iso: 100 }), reference), null);
 assert.equal(estimateLight(ambientReading(20), reference), null);
 assert.equal(estimateLight(null, reference), null);
});

test('camera estimates pause for poor exposure and resume with the same reference', () => {
 const reference = { reading: cameraReading(frame(100)), value: 20 };
 const dark = cameraReading(frame(3)), clipped = cameraReading(frame(252));
 assert.equal(dark.issue, 'dark');
 assert.equal(clipped.issue, 'clipped');
 for (const invalid of [dark, clipped]) assert.equal(estimateLight(invalid, reference), null);
 assert.equal(estimateLight(cameraReading(frame(100)), reference), 20);
});
