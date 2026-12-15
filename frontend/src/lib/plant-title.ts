import type { Plant } from '../api/plants';

// The API display name already includes the short reference for unnamed plants.
export function plantTitle(plant: Pick<Plant, 'givenName' | 'name' | 'strain'>): string {
 return plant.givenName === null ? plant.strain.name : plant.name;
}
