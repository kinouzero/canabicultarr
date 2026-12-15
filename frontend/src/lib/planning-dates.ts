import { instanceDateInput } from './date-time.ts';

export function localPlanningDay(date: Date) {
 return instanceDateInput(date).slice(0, 10);
}

export function asPlanningDate(day: string) { return new Date(`${day}T00:00:00Z`); }

export function shiftPlanningDay(day: string, days: number) {
 const date = asPlanningDate(day);
 date.setUTCDate(date.getUTCDate() + days);
 return date.toISOString().slice(0, 10);
}

export function weekStart(day: string) {
 return shiftPlanningDay(day, -(asPlanningDate(day).getUTCDay() + 6) % 7);
}

export function shiftPlanningMonth(day: string, months: number) {
 const date = asPlanningDate(day);
 date.setUTCDate(1);
 date.setUTCMonth(date.getUTCMonth() + months);
 return date.toISOString().slice(0, 10);
}
