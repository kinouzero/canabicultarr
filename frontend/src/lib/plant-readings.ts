import type { Plant } from '../api/plants';

type Readings = Pick<Plant, 'measurements' | 'summarySensorIds'>;

export function canConfigureChannels(plant: Pick<Plant, 'canManage' | 'measurements'>) {
 return plant.canManage && !!plant.measurements?.length;
}

export function plantSummaryReadings({ measurements = [], summarySensorIds }: Readings) {
 if (summarySensorIds == null) return measurements;
 const byId = new Map(measurements.map(reading => [reading.sensorId, reading]));
 return summarySensorIds.flatMap(id => byId.get(id) ?? []);
}

export function plantDetailReadings(plant: Readings) {
 const readings = plant.measurements ?? [];
 if (!plant.summarySensorIds?.length) return readings;
 const selected = new Set(plant.summarySensorIds);
 return [...plantSummaryReadings(plant), ...readings.filter(reading => !selected.has(reading.sensorId))];
}
