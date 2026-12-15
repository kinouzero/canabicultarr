import type { Plant } from '../api/plants';

const urgentAfterDays = 3;

// The API decides whether an action is due. An early sensor alert can predate the timer.
export function actionDelay(dueAt?: string | null, now = Date.now()) {
 const elapsed = dueAt ? now - Date.parse(dueAt) : NaN;
 const days = elapsed > 0 ? Math.floor(elapsed / 86_400_000) : 0;
 return { days, level: days >= urgentAfterDays ? 'danger' : 'warning' };
}

export function stageDelay(plant: Pick<Plant, 'isOverdue' | 'phaseDueAt'>) {
 return plant.isOverdue ? actionDelay(plant.phaseDueAt) : null;
}
