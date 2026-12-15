import assert from 'node:assert/strict';
import { test } from 'node:test';
import { analyzeTrichomes } from '../src/lib/trichome-analysis.ts';

const colors = {
 background: [36, 75, 47, 255],
 milky: [215, 218, 210, 255],
 amber: [205, 142, 63, 255],
 unknown: [70, 190, 225, 255],
};

// Synthetic optical targets check geometry and color rules, not biological accuracy.
type Target = Exclude<keyof typeof colors, 'background'> | 'clear' | 'stem' | 'blur';
function fixture(targets: readonly Target[], radius = 14) {
 const columns = Math.ceil(Math.sqrt(targets.length));
 const size = radius * 2 + 20;
 const width = columns * size;
 const height = Math.ceil(targets.length / columns) * size;
 const data = new Uint8ClampedArray(width * height * 4);
 for (let y = 0; y < height; y++) {
  for (let x = 0; x < width; x++) {
   const target = targets[Math.floor(y / size) * columns + Math.floor(x / size)];
   const dx = x % size - size / 2;
   const dy = y % size - size / 2;
   const d = Math.sqrt(dx * dx + dy * dy);
   let color = colors.background;
   if (target === 'blur') {
    const weight = 1 / (1 + Math.exp((d - radius) / 2));
    color = colors.background.map((v, i) => v + weight * (colors.milky[i] - v));
   } else if (target === 'stem') {
    if (Math.abs(dx) < 3) color = colors.milky;
   } else if (target === 'clear') {
    if (d <= radius && d > radius - 3) color = colors.milky;
   } else if (target && d <= radius) color = colors[target];
   data.set(color, (y * width + x) * 4);
  }
 }
 return { width, height, data };
}

test('detects bright disks and translucent rims at different scales without counting duplicates', () => {
 for (const [kind, radius, stage] of [['clear', 7, 'early'], ['milky', 14, 'maturing'], ['amber', 30, 'advanced']] as const) {
  const image = fixture(Array(9).fill(kind), radius);
  const result = analyzeTrichomes(image);
  assert.equal(result.quality, 'limited');
  assert.equal(result.issue, null);
  assert.equal(result.stage, stage);
  assert.equal(result.heads.length, 9);
  for (const head of result.heads) {
   assert.equal(head.kind, kind);
   assert.ok(Math.abs(head.radius - radius) <= 2);
   assert.ok(Math.abs(head.x % (image.width / 3) - image.width / 6) <= 2);
   assert.ok(Math.abs(head.y % (image.height / 3) - image.height / 6) <= 2);
  }
 }
});

test('scores sample quality separately from appearance and keeps uncertain objects visible', () => {
 const image = fixture([...Array(14).fill('milky'), ...Array(4).fill('amber'), 'unknown', 'unknown']);
 const result = analyzeTrichomes(image);
 assert.equal(result.heads.filter(h => h.kind === 'unknown').length, 2);
 assert.equal(result.quality, 'good');
 assert.equal(result.stage, 'maturing');
 assert.deepEqual(analyzeTrichomes(image), result);
});

test('withholds the stage for too few circles, non-round structures, ambiguity and mixed appearances', () => {
 for (const [targets, issue] of [
  [Array(5).fill('milky'), 'few'],
  [Array(12).fill('stem'), 'few'],
  [[...Array(6).fill('amber'), ...Array(6).fill('unknown')], 'uncertain'],
  [[...Array(6).fill('clear'), ...Array(5).fill('milky')], 'uncertain'],
  [Array(12).fill('blur'), 'blur'],
 ] as const) {
  const result = analyzeTrichomes(fixture(targets));
  assert.equal(result.issue, issue);
  assert.equal(result.quality, 'insufficient');
  assert.equal(result.stage, null);
 }
});

test('ignores clipped and transparent frames before assigning any stage', () => {
 const frame = fixture(Array(9).fill('amber'));
 for (const value of [0, 255]) {
  frame.data.fill(value);
  assert.deepEqual(analyzeTrichomes(frame), { heads: [], quality: 'insufficient', issue: 'exposure', stage: null });
 }
});

test('bounds dense-frame output and rejects impossible or oversized RGBA buffers', () => {
 const frame = fixture(Array(400).fill('milky'), 7);
 assert.equal(analyzeTrichomes(frame).heads.length, 256);
 for (const width of [0, -1, 0.5, 1281, frame.width - 1]) {
  assert.throws(() => analyzeTrichomes({ ...frame, width }), RangeError);
 }
});
