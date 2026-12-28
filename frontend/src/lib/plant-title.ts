import type { Plant } from '../api/plants';
import { splitPlantLabel } from './plant-label.js';

export type PlantIdentity = Pick<Plant, 'id' | 'name'> & Partial<Pick<Plant, 'givenName' | 'strain'>>;

export function plantHeading(plant: PlantIdentity) {
 if (plant.givenName != null) return { title: plant.name };
 if (plant.givenName === null && plant.strain) return { title: plant.strain.name, reference: plant.id };
 return splitPlantLabel(plant.id, plant.name);
}

export function plantTitle(plant: PlantIdentity): string {
 return plantHeading(plant).title;
}

export function plantOption(plant: PlantIdentity) {
 const { title, reference } = plantHeading(plant);
 return { id: plant.id, name: title, detail: reference ? '#' + reference.slice(0, 8) : '' };
}
