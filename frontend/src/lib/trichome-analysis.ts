type PixelImage = { width: number; height: number; data: Uint8ClampedArray };
type Circle = { x: number; y: number; radius: number };
type Head = Circle & { kind: 'clear' | 'milky' | 'amber' | 'unknown' };
export type TrichomeAnalysis = {
 heads: Head[];
 quality: 'insufficient' | 'limited' | 'good';
 issue: 'blur' | 'exposure' | 'few' | 'uncertain' | null;
 stage: 'early' | 'maturing' | 'advanced' | null;
};

const directions = Array.from({ length: 24 }, (_, i) => {
 const angle = i * Math.PI / 12;
 return [Math.cos(angle), Math.sin(angle)];
});

function luminance(image: PixelImage, scale: number) {
 const { width, data } = image;
 const w = Math.floor(width / scale);
 const h = Math.floor(image.height / scale);
 const gray = new Uint8Array(w * h);
 let clipped = 0;
 for (let y = 0; y < h; y++) {
  for (let x = 0; x < w; x++) {
   let total = 0;
   for (let j = 0; j < scale; j++) {
    let i = ((y * scale + j) * width + x * scale) * 4;
    for (let k = 0; k < scale; k++, i += 4) {
     total += (data[i] * 0.299 + data[i + 1] * 0.587 + data[i + 2] * 0.114) * data[i + 3] / 255;
    }
   }
   const value = total / (scale * scale);
   gray[y * w + x] = value;
   if (value < 18 || value > 245) clipped++;
  }
 }
 return { gray, w, h, clipped };
}

function sobel(gray: Uint8Array, w: number, i: number) {
 const a = gray[i + w + 1] - gray[i - w - 1];
 const b = gray[i - w + 1] - gray[i + w - 1];
 const gx = a + b + 2 * (gray[i + 1] - gray[i - 1]);
 const gy = a - b + 2 * (gray[i + w] - gray[i - w]);
 return { gx, gy, magnitude: Math.sqrt(gx * gx + gy * gy) };
}

// Sobel gradients on a bright rim point toward the center. Vote on a two-pixel grid
// at three resolutions to cover 5–40 px radii without a full 3D Hough accumulator.
function findCenters({ gray, w, h }: ReturnType<typeof luminance>) {
 const stride = Math.ceil(w / 2);
 const votes = new Uint16Array(stride * Math.ceil(h / 2));
 let edges = 0;
 let sharp = 0;
 for (let y = 1; y < h - 1; y++) {
  for (let x = 1; x < w - 1; x++) {
   const i = y * w + x;
   const { gx, gy, magnitude } = sobel(gray, w, i);
   if (magnitude < 96) continue;
   edges++;
   const laplacian = 4 * gray[i] - gray[i - 1] - gray[i + 1] - gray[i - w] - gray[i + w];
   if (Math.abs(laplacian) > 20) sharp++;
   for (let r = 5; r <= 10; r++) {
    const cx = x + r * gx / magnitude;
    const cy = y + r * gy / magnitude;
    if (cx >= 5 && cy >= 5 && cx < w - 5 && cy < h - 5) {
     votes[Math.floor(cy / 2) * stride + Math.floor(cx / 2)]++;
    }
   }
  }
 }
 const peaks: number[] = [];
 for (let i = 0; i < votes.length; i++) {
  if (votes[i] < 28) continue;
  if (votes[i] > votes[i - 1] && votes[i] >= votes[i + 1] &&
      votes[i] > votes[i - stride] && votes[i] >= votes[i + stride]) peaks.push(i);
 }
 peaks.sort((a, b) => votes[b] - votes[a]);
 return { peaks: peaks.slice(0, 1024), stride, blurry: sharp < 20 || sharp < edges * 0.08 };
}

// Check for an outward drop in brightness around most of the circumference.
// A single glint or an elongated stem should not qualify as a whole head.
function fitCircle({ gray, w, h }: ReturnType<typeof luminance>, x: number, y: number, scale: number) {
 let best = null;
 for (let r = scale === 1 ? 5 : 6; r <= 10; r++) {
  if (x < r + 2 || y < r + 2 || x >= w - r - 2 || y >= h - r - 2) break;
  let score = 0;
  let support = 0;
  for (const [dx, dy] of directions) {
   const inside = (y + Math.round(dy * (r - 1))) * w + x + Math.round(dx * (r - 1));
   const outside = (y + Math.round(dy * (r + 1))) * w + x + Math.round(dx * (r + 1));
   const edge = (y + Math.round(dy * r)) * w + x + Math.round(dx * r);
   const contrast = Math.max(gray[inside], gray[edge]) - gray[outside];
   if (contrast < 24) continue;
   const { gx, gy, magnitude } = sobel(gray, w, edge);
   if (gx * dx + gy * dy >= -0.9 * magnitude) continue;
   support++;
   score += Math.min(contrast, 80);
  }
  if (support >= 16 && (!best || score > best.score)) best = { radius: r, score };
 }
 return best;
}

function classify({ width, data }: PixelImage, { x, y, radius }: Circle): Head['kind'] {
 let amber = 0;
 let milky = 0;
 let clear = 0;
 for (const [dx, dy] of directions) {
  const offset = (r: number) => ((y + Math.round(dy * r)) * width + x + Math.round(dx * r)) * 4;
  const i = offset(radius * 0.5);
  const r = data[i], g = data[i + 1], b = data[i + 2];
  const high = Math.max(r, g, b);
  const low = Math.min(r, g, b);
  if (data[i + 3] < 240 || low > 245 || high < 35) continue;
  // A distinct rim with a center resembling the surrounding tissue is a
  // transparency proxy. A dark or tinted center alone is inconclusive.
  const outer = offset(radius * 1.2);
  const rim = Math.max(...[0.8, 0.9, 1, 1.1].map(f => data[offset(radius * f) + 1]));
  const distance = Math.abs(r - data[outer]) + Math.abs(g - data[outer + 1]) + Math.abs(b - data[outer + 2]);
  if (distance < 90 && rim - g > 25) clear++;
  else if (r > 100 && r - g > 15 && g - b > 12 && g >= r * 0.45 && b < r * 0.75) amber++;
  else if (low >= 135 && high - low <= high * 0.22) milky++;
 }
 if (amber >= 14) return 'amber';
 if (milky >= 14) return 'milky';
 if (clear >= 12) return 'clear';
 return 'unknown';
}

export function analyzeTrichomes(image: PixelImage): TrichomeAnalysis {
 const { width, height, data } = image;
 if (![width, height].every(side => Number.isInteger(side) && side > 0 && side <= 1280)
     || data.length !== width * height * 4) throw new RangeError('Invalid analysis image');

 const heads: Head[] = [];
 const insufficient = (issue: TrichomeAnalysis['issue']): TrichomeAnalysis =>
  ({ heads, issue, quality: 'insufficient', stage: null });
 const candidates: (Circle & { score: number })[] = [];
 for (const scale of [1, 2, 4]) {
  const plane = luminance(image, scale);
  if (scale === 1 && plane.clipped > width * height * 0.65) return insufficient('exposure');
  const { peaks, stride, blurry } = findCenters(plane);
  if (scale === 1 && blurry) return insufficient('blur');
  for (const peak of peaks) {
   const x = (peak % stride) * 2;
   const y = Math.floor(peak / stride) * 2;
   let best = null;
   for (let cx = x; cx <= x + 1; cx++) {
    for (let cy = y; cy <= y + 1; cy++) {
     const fit = fitCircle(plane, cx, cy, scale);
     if (fit && (!best || fit.score > best.score)) best = {
      x: cx * scale + Math.floor(scale / 2), y: cy * scale + Math.floor(scale / 2),
      radius: fit.radius * scale, score: fit.score,
     };
    }
   }
   if (best) candidates.push(best);
  }
 }

 // Retain the strongest match for each object across adjacent scales.
 for (const { x, y, radius } of candidates.sort((a, b) => b.score - a.score)) {
  if (heads.some(head => (head.x - x) ** 2 + (head.y - y) ** 2 < (0.8 * (radius + head.radius)) ** 2)) continue;
  heads.push({ x, y, radius, kind: classify(image, { x, y, radius }) });
  if (heads.length === 256) break;
 }

 if (heads.length < 6) return insufficient('few');
 const counts = { amber: 0, milky: 0, clear: 0, unknown: 0 };
 for (const head of heads) counts[head.kind]++;
 const known = heads.length - counts.unknown;
 // These cutoffs describe visual dominance and sample quality only.
 if (known < 6 || known < heads.length * 2 / 3) return insufficient('uncertain');
 const dominant = known * 0.6;
 const stage = counts.clear >= dominant ? 'early'
  : counts.milky >= dominant ? 'maturing'
  : counts.amber >= dominant ? 'advanced' : null;
 if (!stage) return insufficient('uncertain');
 return { heads, stage, issue: null, quality: known >= 18 && known >= heads.length * 0.8 ? 'good' : 'limited' };
}
