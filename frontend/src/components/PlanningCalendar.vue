<script setup lang="ts">
import PlantLabel from './PlantLabel.vue';
import { computed, nextTick, onScopeDispose, ref, useId, watch } from 'vue';
import { NPopover } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import AppIcon from './AppIcon.vue';
import { planningCellKey as key, planningPreviewSize, type PlanningCalendarCell, type PlanningPreview } from '../api/insights';
import { actionLabel, phaseLabel } from '../lib/lifecycle';
import { formatDateTime } from '../lib/date-time';
import { asPlanningDate, shiftPlanningDay } from '../lib/planning-dates';

const props = defineProps<{
 firstDay: string; month: string; today: string; selectedDay: string;
 cells: PlanningCalendarCell[]; details: Record<string, PlanningPreview>;
}>();
const emit = defineEmits<{ select: [day: string]; inspect: [cell: PlanningCalendarCell]; more: [cell: PlanningCalendarCell] }>();
const { t, locale } = useI18n();
const weekdays = computed(() => {
 const format = new Intl.DateTimeFormat(locale.value, { weekday: 'short', timeZone: 'UTC' });
 return Array.from({ length: 7 }, (_, index) => format.format(asPlanningDate(shiftPlanningDay(props.firstDay, index))));
});
const days = computed(() => {
 const grouped = new Map<string, PlanningCalendarCell[]>();
 for (const cell of props.cells) {
  if (!grouped.has(cell.day)) grouped.set(cell.day, []);
  grouped.get(cell.day)!.push(cell);
 }
 return Array.from({ length: 42 }, (_, index) => {
  const day = shiftPlanningDay(props.firstDay, index);
  return { day, cells: grouped.get(day) ?? [] };
 });
});
const fullDate = computed(() => new Intl.DateTimeFormat(locale.value, { dateStyle: 'full', timeZone: 'UTC' }));
const tooltipId = useId();
const icons = { lifecycle: 'clock', watering: 'water', maintenance: 'scissors' };
function triggerId(cell: PlanningCalendarCell) { return `${tooltipId}-button-${key(cell)}`; }
function contentId(cell: PlanningCalendarCell) { return `${tooltipId}-content-${key(cell)}`; }
const hover = ref('');
const focus = ref('');
const pinned = ref('');
const expanded = ref(false);
const activeTooltip = computed(() => pinned.value || hover.value || focus.value);
let timer: ReturnType<typeof setTimeout> | undefined;
let restoringFocus = false;
function show(cell: PlanningCalendarCell, delay?: number) {
 if (pinned.value || restoringFocus) return;
 if (delay === undefined) { focus.value = key(cell); emit('inspect', cell); return; }
 clearTimeout(timer);
 if (hover.value === key(cell)) return;
 timer = setTimeout(() => { hover.value = key(cell); emit('inspect', cell); }, delay);
}
function leave() {
 clearTimeout(timer);
 timer = setTimeout(() => { hover.value = ''; }, 120);
}
function keepOpen() { clearTimeout(timer); }
function dismiss() { clearTimeout(timer); hover.value = ''; focus.value = ''; pinned.value = ''; expanded.value = false; }
function chooseDay(day: string) { dismiss(); emit('select', day); }
async function chooseAction(cell: PlanningCalendarCell, event: MouseEvent) {
 const opening = pinned.value !== key(cell);
 dismiss();
 if (!opening) return;
 pinned.value = key(cell);
 emit('inspect', cell);
 if (event.detail === 0) {
  await nextTick();
  document.getElementById(contentId(cell))?.focus();
 }
}
function closeOutside(cell: PlanningCalendarCell, event: MouseEvent) {
 if (pinned.value === key(cell) && !event.composedPath().some(node => node instanceof Element && node.id === triggerId(cell))) dismiss();
}
function closeWithFocus(cell: PlanningCalendarCell) {
 dismiss();
 restoringFocus = true;
 document.getElementById(triggerId(cell))?.focus();
 restoringFocus = false;
}
function previewRows(cell: PlanningCalendarCell) {
 const rows = props.details[key(cell)]?.page?.data ?? [];
 return expanded.value ? rows : rows.slice(0, planningPreviewSize);
}
function status(cell: PlanningCalendarCell) { return t(cell.completed ? 'operations.planning.completed' : 'operations.planning.expected'); }
function kind(cell: PlanningCalendarCell) { return t(`operations.planning.kinds.${cell.kind}`); }
function remaining(cell: PlanningCalendarCell) {
 const detail = props.details[key(cell)]?.page;
 return detail ? Math.max(0, detail.meta.total - previewRows(cell).length) : 0;
}
function showMore(cell: PlanningCalendarCell) {
 const cached = props.details[key(cell)]?.page?.data.length ?? 0;
 if (expanded.value || cached <= planningPreviewSize) emit('more', cell);
 expanded.value = true;
}
watch(() => props.cells, cells => {
 if (activeTooltip.value && !cells.some(cell => key(cell) === activeTooltip.value)) dismiss();
});
onScopeDispose(() => clearTimeout(timer));
function label(cell: PlanningCalendarCell) {
 return t('operations.planning.calendarIndicator', { count: cell.count, kind: kind(cell), status: status(cell) });
}
</script>

<template>
 <div class="planning-calendar" :aria-label="t('operations.planning.calendar')" data-testid="planning-calendar">
  <span v-for="name in weekdays" :key="name" class="weekday">{{ name }}</span>
  <div v-for="{ day, cells: entries } in days" :key="day" class="calendar-day" :class="{ outside: !day.startsWith(month), selected: selectedDay === day }" @click.self="chooseDay(day)">
   <button type="button" class="day-number" :aria-label="fullDate.format(asPlanningDate(day))" :aria-current="today === day ? 'date' : undefined"
    :aria-pressed="selectedDay === day" @click="chooseDay(day)">{{ Number(day.slice(-2)) }}</button>
   <div v-if="entries.length" class="day-actions" @click.self="chooseDay(day)">
    <NPopover v-for="cell in entries" :key="key(cell)" placement="top" trigger="manual" :show="activeTooltip === key(cell)" @clickoutside="closeOutside(cell, $event)">
     <template #trigger>
      <button :id="triggerId(cell)" type="button" class="calendar-action" :class="{ completed: cell.completed }" :aria-label="label(cell)"
       aria-haspopup="dialog" :aria-expanded="pinned === key(cell)" :aria-controls="pinned === key(cell) ? contentId(cell) : undefined"
       :aria-describedby="activeTooltip === key(cell) && !pinned ? contentId(cell) : undefined" @pointerenter="event => event.pointerType !== 'touch' && show(cell, 180)" @pointerleave="leave" @focus="event => (event.target as HTMLElement).matches(':focus-visible') && show(cell)" @blur="focus = ''" @keydown.esc.stop="dismiss" @click="chooseAction(cell, $event)">
       <AppIcon :name="icons[cell.kind]" /><span aria-hidden="true">{{ cell.count > 99 ? '99+' : cell.count }}</span>
      </button>
     </template>
     <div :id="contentId(cell)" class="calendar-tooltip" :role="pinned === key(cell) ? 'dialog' : 'tooltip'" :aria-label="pinned === key(cell) ? label(cell) : undefined" :tabindex="pinned === key(cell) ? -1 : undefined" @pointerenter="keepOpen" @pointerleave="leave" @keydown.esc.stop="closeWithFocus(cell)">
      <div class="tooltip-heading"><AppIcon :name="icons[cell.kind]" /><strong>{{ kind(cell) }}</strong><span>{{ status(cell) }} · {{ cell.count }}</span></div>
      <ul v-if="details[key(cell)]?.page" :id="`${contentId(cell)}-rows`" class="tooltip-tasks">
       <li v-for="task in previewRows(cell)" :key="task.eventId ?? task.id">
        <PlantLabel :plant="task" v-slot="{ title }"><strong>{{ title }}</strong></PlantLabel>
        <small v-if="task.eventStage">{{ phaseLabel(task.eventStage.id, t, task.eventStage) }}</small>
        <small v-if="task.action">{{ actionLabel(task.action.id, t, task.action) }}</small>
        <small v-if="task.kind === 'watering' && task.withProducts != null">{{ t(task.withProducts ? 'plants.watering.with' : 'plants.watering.without') }}</small>
        <time v-if="task.kind !== 'watering' || task.eventId" :datetime="task.dueAt">{{ formatDateTime(task.dueAt, locale, 'time') }}</time>
       </li>
      </ul>
      <span v-if="details[key(cell)]?.failed" role="status">{{ t('auth.errors.requestFailed') }}</span>
      <span v-else-if="!details[key(cell)]?.page" role="status">{{ t('insights.loading') }}</span>
      <div v-if="pinned === key(cell) && (remaining(cell) || expanded)" class="tooltip-actions">
       <button v-if="remaining(cell)" type="button" :aria-controls="`${contentId(cell)}-rows`" :disabled="details[key(cell)]?.pending" @click="showMore(cell)"><AppIcon name="chevron" />{{ t('operations.planning.calendarMore', remaining(cell)) }}</button>
       <button v-if="expanded && previewRows(cell).length > planningPreviewSize" type="button" class="reduce-preview" @click="expanded = false"><AppIcon name="chevron" />{{ t('plants.measurements.less') }}</button>
      </div>
      <small v-else-if="remaining(cell)">{{ t('operations.planning.calendarMore', remaining(cell)) }}</small>
     </div>
    </NPopover>
   </div>
  </div>
 </div>
</template>

<style scoped>
.planning-calendar { --calendar-control-size: 2rem; display: grid; grid-template-columns: repeat(7, minmax(0, 1fr)); gap: var(--space-1); }
.weekday { text-align: center; padding: var(--space-1); color: var(--theme-muted); font-size: .75rem; }
.calendar-day { display: grid; min-width: 0; align-content: start; justify-items: start; gap: var(--space-1); min-height: 5rem; padding: var(--space-1); background: var(--theme-subtle); border: 1px solid var(--theme-border); border-radius: .5rem; cursor: pointer; }
.calendar-day.selected { border-color: var(--theme-focus); background: color-mix(in srgb, var(--theme-focus) 14%, var(--theme-subtle)); }
.day-number, .calendar-action { display: inline-flex; align-items: center; justify-content: center; gap: var(--space-0-5); inline-size: var(--calendar-control-size); max-inline-size: 100%; block-size: var(--calendar-control-size); min-width: 0; box-sizing: border-box; padding: var(--space-0-5); color: var(--theme-text); background: transparent; border: 0; border-radius: .3rem; cursor: pointer; font: inherit; }
.day-number { font-weight: 650; }
.day-number[aria-current='date'] { color: var(--theme-focus); text-decoration: underline; }
.outside .day-number { color: var(--theme-muted); }
.day-actions { display: flex; flex-wrap: wrap; gap: var(--space-0-5); width: 100%; }
.calendar-action { width: auto; padding: 0 .4rem; border: 1px solid color-mix(in srgb, currentColor 32%, var(--theme-border)); background: color-mix(in srgb, currentColor 10%, var(--theme-surface)); font-size: .72rem; font-weight: 650; font-variant-numeric: tabular-nums; }
.calendar-action:hover, .calendar-action:focus-visible { background: color-mix(in srgb, currentColor 20%, var(--theme-surface)); }
.calendar-action[aria-expanded='true'] { border-color: currentColor; }
.calendar-action.completed { color: var(--theme-success); }
.calendar-action:not(.completed) { color: var(--theme-warning); }
.calendar-action svg { width: .85rem; height: .85rem; flex-shrink: 0; }
.calendar-tooltip { display: grid; gap: var(--space-2); width: min(17rem, calc(100vw - 3rem)); overflow-wrap: anywhere; user-select: text; -webkit-user-select: text; }
.tooltip-heading { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-2); }
.tooltip-heading > span { margin-inline-start: auto; font-size: .75rem; }
.tooltip-heading svg { width: 1rem; height: 1rem; }
.tooltip-tasks { display: grid; gap: var(--space-1); padding: 0; margin: 0; list-style: none; max-block-size: min(17rem, 45vh); overflow-y: auto; overscroll-behavior: contain; }
.tooltip-tasks li { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: var(--space-0-5) var(--space-2); padding-block-start: var(--space-1); border-block-start: 1px solid color-mix(in srgb, currentColor 20%, transparent); }
.tooltip-tasks li > strong { grid-column: 1; font-weight: 600; }
.tooltip-tasks li > small, .tooltip-tasks li > :deep(.record-reference) { grid-column: 1; }
.tooltip-tasks time { grid-column: 2; grid-row: 1; font-size: .75rem; }
.tooltip-actions { display: flex; flex-wrap: wrap; gap: var(--space-2); }
.tooltip-actions button { display: inline-flex; align-items: center; gap: var(--space-1); padding: var(--space-1) 0; border: 0; background: transparent; color: inherit; font: inherit; font-size: .75rem; text-decoration: underline; text-underline-offset: .15rem; cursor: pointer; }
.tooltip-actions button:disabled { opacity: .65; cursor: wait; }
.tooltip-actions button:focus-visible { outline: 2px solid var(--theme-focus); outline-offset: 2px; }
.tooltip-actions svg { width: .75rem; height: .75rem; }
.tooltip-actions .reduce-preview svg { transform: rotate(90deg); }
@media (max-width: 600px) {
 .planning-calendar { --calendar-control-size: 1.625rem; }
 .calendar-day { min-height: 3.75rem; padding: var(--space-0-5); }
 .calendar-action { gap: .1rem; padding-inline: .15rem; font-size: .62rem; }
 .calendar-action svg { width: .75rem; height: .75rem; }
}
</style>
