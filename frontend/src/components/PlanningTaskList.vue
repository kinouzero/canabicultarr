<script setup lang="ts">
import PlantLabel from './PlantLabel.vue';
import { useI18n } from 'vue-i18n';
import AppIcon from './AppIcon.vue';
import RecordCardSelection from './RecordCardSelection.vue';
import type { PlanningTask } from '../api/insights';
import { formatDateTime } from '../lib/date-time';
import { actionLabel, phaseLabel } from '../lib/lifecycle';

defineProps<{ tasks: PlanningTask[]; selected: string[]; selectable: boolean; layout?: 'week' }>();
const emit = defineEmits<{ open: [id: string]; select: [id: string, value: boolean] }>();
const { t, locale } = useI18n();
function label(task: PlanningTask) {
 if (task.action) return actionLabel(task.action.id, t, task.action);
 if (!task.eventId && task.kind === 'watering') return t('operations.planning.watering');
 return t(`operations.planning.kinds.${task.kind}`);
}
</script>

<template>
 <ul class="operations-list planning-tasks" :class="{ 'planning-week-tasks': layout === 'week' }">
  <li v-for="task in tasks" :key="task.eventId ?? `${task.kind}:${task.id}`">
   <RecordCardSelection v-if="selectable && task.canManage" :selection="{
    label: t('operations.planning.selectPlant', { name: task.name }), checked: selected.includes(task.id), toggle: value => emit('select', task.id, value),
   }" />
   <span class="planning-task-icon" :class="{ 'task-done': task.eventId }"><AppIcon :name="task.kind === 'watering' ? 'water' : task.kind === 'maintenance' ? 'scissors' : task.action?.icon ?? 'clock'" /></span>
   <div class="planning-task-copy">
    <button type="button" class="insight-link" @click="emit('open', task.id)"><PlantLabel :plant="task" /></button>
    <span class="planning-task-label">
     {{ label(task) }}
     <template v-if="task.eventStage"> · {{ phaseLabel(task.eventStage.id, t, task.eventStage) }}</template>
     <template v-if="layout === 'week' && task.kind === 'watering' && task.withProducts != null"> · {{ t(task.withProducts ? 'plants.watering.with' : 'plants.watering.without') }}</template>
    </span>
   </div>
   <span v-if="task.eventId || layout === 'week'" class="completed-task" :class="{ 'task-pending': !task.eventId }"><AppIcon :name="task.eventId ? 'check' : 'clock'" />{{ t(task.eventId ? 'operations.planning.completed' : 'operations.planning.expected') }}</span>
   <time v-if="task.kind !== 'watering' || task.eventId" :datetime="task.dueAt">{{ formatDateTime(task.dueAt, locale) }}</time>
  </li>
 </ul>
</template>

<style scoped>
.completed-task { display: inline-flex; align-items: center; gap: var(--space-1); color: var(--theme-muted); font-size: .75rem; }
.planning-task-copy, .planning-task-icon { display: contents; }
.planning-week-tasks li { display: grid; grid-template-columns: auto minmax(0, 1fr) auto auto; gap: var(--space-1) var(--space-2); min-width: 0; }
.planning-week-tasks li:has(> .record-card-selection) { grid-template-columns: auto auto minmax(0, 1fr) auto auto; }
.planning-week-tasks li:first-child { padding-block-start: 0; }
.planning-week-tasks .planning-task-icon { display: grid; place-items: center; width: 1.8rem; height: 1.8rem; align-self: start; border-radius: .45rem; color: var(--theme-warning); background: var(--theme-subtle); }
.planning-week-tasks .task-done, .planning-week-tasks .completed-task:not(.task-pending) { color: var(--theme-success); }
.planning-week-tasks .task-pending { color: var(--theme-warning); }
.planning-week-tasks .planning-task-copy { display: grid; gap: var(--space-0-5); min-width: 0; }
.planning-week-tasks .planning-task-copy button { color: var(--theme-text); font-weight: 650; text-decoration: none; }
.planning-week-tasks .planning-task-copy button:hover { text-decoration: underline; }
.planning-week-tasks .planning-task-label { color: var(--theme-muted); font-size: .75rem; overflow-wrap: anywhere; }
.planning-week-tasks time { justify-self: end; }
@media (max-width: 600px) {
 .planning-week-tasks li { grid-template-columns: auto minmax(0, 1fr) auto; }
 .planning-week-tasks li:has(> .record-card-selection) { grid-template-columns: auto auto minmax(0, 1fr) auto; }
 .planning-week-tasks .completed-task { grid-column: 2; }
 .planning-week-tasks li:has(> .record-card-selection) .completed-task { grid-column: 3; }
 .planning-week-tasks time { grid-column: -2; grid-row: 2; }
}
</style>
