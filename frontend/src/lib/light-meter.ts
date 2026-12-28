export interface PpfdReference {
 lux: number;
 ppfd: number;
}

export function ambientReading(lux: number | null): number | null {
 return lux !== null && Number.isFinite(lux) && lux >= 0 ? lux : null;
}

export function estimatePpfd(lux: number | null, reference: PpfdReference | null) {
 if (lux === null || ambientReading(lux) === null || !reference) return null;
 if (!Number.isFinite(reference.lux) || reference.lux <= 0 ||
     !Number.isFinite(reference.ppfd) || reference.ppfd <= 0) return null;
 const estimate = reference.ppfd * (lux / reference.lux);
 return Number.isFinite(estimate) ? estimate : null;
}
