// The camera frame is center-cropped to the same aspect ratio as the preview.
export const spotWidth = .2;
type Frame = Pick<ImageData, 'data' | 'width' | 'height'>;
type Exposure = MediaTrackSettings & { exposureMode?: string; exposureTime?: number; iso?: number };
export interface LightReading {
 mode: 'sensor' | 'compensated' | 'manual' | 'auto';
 level: number;
 signal: number | null;
 issue?: 'dark' | 'clipped';
}
export interface LightReference {
 reading: LightReading;
 value: number;
}

export function ambientReading(lux: number | null): LightReading | null {
 if (lux === null || !Number.isFinite(lux) || lux < 0) return null;
 return { mode: 'sensor', level: lux, signal: lux };
}

// Relative luminance is computed in linear sRGB, not from gamma-encoded bytes.
const linear = Array.from({ length: 256 }, (_, value) => {
 const channel = value / 255;
 return channel <= .04045 ? channel / 12.92 : ((channel + .055) / 1.055) ** 2.4;
});

export function cameraReading({ data, width, height }: Frame, settings: Exposure = {}): LightReading {
 const size = Math.round(width * spotWidth);
 const left = Math.floor((width - size) / 2);
 const top = Math.floor((height - size) / 2);
 let total = 0, clipped = 0, dark = 0;
 for (let y = top; y < top + size; y++) {
  for (let i = (y * width + left) * 4; i < (y * width + left + size) * 4; i += 4) {
   const r = data[i], g = data[i + 1], b = data[i + 2];
   const peak = Math.max(r, g, b);
   if (peak >= 250) clipped++;
   if (peak <= 12) dark++;
   total += .2126 * linear[r] + .7152 * linear[g] + .0722 * linear[b];
  }
 }
 const count = size * size;
 const level = total / count;
 // Suppress physical estimates near the noise floor or when highlights are clipped.
 const issue = clipped >= count * .05 ? 'clipped' : dark >= count * .5 || level < .005 ? 'dark' : undefined;
 const { iso = 0, exposureTime = 0 } = settings;
 const compensate = iso > 0 && exposureTime > 0 && Number.isFinite(iso * exposureTime);
 const mode = compensate ? 'compensated' : settings.exposureMode === 'manual' ? 'manual' : 'auto';
 return { level, mode, issue, signal: issue ? null : level / (compensate ? iso * exposureTime : 1) };
}

// Each unit is calibrated independently against the same source and exposure model.
export function estimateLight(current: LightReading | null, reference?: LightReference) {
 if (!current || current.signal === null || !reference || reference.reading.mode !== current.mode) return null;
 const { reading: { signal }, value } = reference;
 if (signal === null || signal <= 0 || !Number.isFinite(signal) || value <= 0) return null;
 const estimate = value * (current.signal / signal);
 return Number.isFinite(estimate) ? estimate : null;
}
