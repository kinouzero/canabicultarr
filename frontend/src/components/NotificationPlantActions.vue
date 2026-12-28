<script setup lang="ts">
import PlantLabel from './PlantLabel.vue';
import { computed, useId } from 'vue';
import { NButton as Button } from 'naive-ui';
import { RouterLink } from 'vue-router';
import { useI18n } from 'vue-i18n';
import AppIcon from './AppIcon.vue';
import CollectionPagination from './CollectionPagination.vue';
import ListActionButton from './ListActionButton.vue';
import LocationTrail from './LocationTrail.vue';
import type { InboxPlantActions, PlantReminder, ReminderForm, ReminderGrouping } from '../api/notifications';
import { actionDelay } from '../lib/action-delay';
import { formatDateTime } from '../lib/date-time';
import { actionLabel } from '../lib/lifecycle';
import { registerModuleMessages } from '../lib/locale-messages';
import { plantActionIcon } from '../lib/plant-action-icon';
import { panelPaths } from '../router';
import en from '../locales/en/plants.json';
import fr from '../locales/fr/plants.json';

const props = defineProps<{ actions: InboxPlantActions; busy: boolean; grouping: ReminderGrouping; roundIndex: number | null }>();
const emit = defineEmits<{ page: [value: number]; open: []; group: [value: ReminderGrouping]; form: [value: ReminderForm]; snooze: [plant: PlantReminder]; round: [active: boolean]; step: [direction: -1 | 1] }>();
const { t, n, locale, mergeLocaleMessage } = useI18n({ useScope: 'global' });
registerModuleMessages(mergeLocaleMessage, { en: { plants: en }, fr: { plants: fr } });
const id = useId();
const groupingOptions = ['urgency', 'location'] as const;
function wateringDetails(reason: PlantReminder['wateringReason']) {
 if (!reason) return null;
 if (reason.type === 'moisture') {
  return {
   label: t('plants.watering.lowMoisture', { percent: n(reason.percent), threshold: n(reason.threshold) }),
   time: reason.observedAt, dateLabel: 'notifications.inbox.measured',
  };
 }
 return {
  label: t('notifications.inbox.elapsed', { duration: t('plants.durationDays', reason.days) }),
  time: reason.dueAt, dateLabel: 'notifications.inbox.deadline',
 };
}
const rows = computed(() => props.actions.items.map(item => {
 const stage = item.lifecycle;
 const action = stage?.action;
 return {
  ...item,
  water: wateringDetails(item.wateringReason),
  stage: stage && {
   id: action?.id,
   ...actionDelay(stage.dueAt),
   icon: action ? action.icon || plantActionIcon(action.id) : 'clock',
   label: action ? actionLabel(action.id, t, action) : t('notifications.inbox.lifecycleDue'),
   dueAt: stage.dueAt,
  },
 };
}));
const current = computed(() => props.roundIndex === null ? null : rows.value[props.roundIndex]);
const position = computed(() => props.actions.offset + (props.roundIndex ?? 0) + 1);
const groups = computed(() => {
 if (current.value) return [{ key: 'round', plants: [current.value], location: null }];
 const byLocation = props.grouping === 'location';
 const entries = new Map<string, typeof rows.value>();
 for (const row of rows.value) {
  const key = byLocation ? row.location?.id ?? 'none' : row.stage?.level === 'danger' ? 'overdue' : 'due';
  if (!entries.has(key)) entries.set(key, []);
  entries.get(key)!.push(row);
 }
 return [...entries].map(([key, plants]) => ({ key, plants, location: byLocation ? plants[0]?.location : null }));
});
</script>

<template>
 <section class="inbox-actions" :class="{ 'round-mode': current }" :aria-label="t('notifications.inbox.actionsDue')">
  <div v-if="current" class="round-heading">
   <Button type="default" size="small" :disabled="busy" @click="emit('round', false)">
    <template #icon><AppIcon name="menu" /></template>{{ t('notifications.inbox.backToList') }}
   </Button>
   <span class="round-position" role="status" aria-atomic="true" :aria-label="current.name">
    {{ t('notifications.inbox.position', { current: position, total: actions.total }) }}
   </span>
  </div>
  <div v-else class="reminder-toolbar">
   <Button type="default" size="small" :disabled="busy" :aria-label="t('notifications.inbox.startRound')" @click="emit('round', true)">
    <template #icon><AppIcon name="location" /></template>{{ t('notifications.inbox.round') }}
    <span class="plant-count">{{ t('notifications.inbox.plantsDue', actions.total) }}</span>
   </Button>
   <div role="group" :aria-label="t('notifications.inbox.groupBy')">
    <button v-for="value in groupingOptions" :key="value" type="button" :disabled="busy" :aria-pressed="grouping === value" @click="emit('group', value)">
     <AppIcon :name="value === 'urgency' ? 'clock' : 'building'" />{{ t(`notifications.inbox.${value}`) }}
    </button>
   </div>
  </div>
  <section v-for="group in groups" :key="group.key">
   <h3 v-if="!current" class="reminder-group" :data-severity="group.key">
    <LocationTrail v-if="group.location" plain :location="group.location" />
    <template v-else-if="grouping === 'location'">{{ t('notifications.inbox.noLocation') }}</template>
    <template v-else><AppIcon :name="group.key === 'overdue' ? 'clock' : 'calendar'" />{{ t(`notifications.inbox.${group.key}`) }}</template>
   </h3>
   <ul class="inbox-action-list">
    <li v-for="item in group.plants" :key="item.id">
     <RouterLink class="inbox-action-link" :to="{ path: panelPaths.plants, query: { plant: item.id } }" @click="emit('open')">
      <PlantLabel :plant="item" v-slot="{ title }"><strong :title="title">{{ title }}<AppIcon class="inbox-chevron" name="chevron" /></strong></PlantLabel>
      <LocationTrail v-if="current || grouping !== 'location'" plain :location="item.location" />
     </RouterLink>
     <div class="plant-tasks">
      <component v-if="item.wateringDue" :is="item.canManage ? 'button' : 'span'" class="plant-task"
       :type="item.canManage ? 'button' : undefined" :disabled="busy || undefined"
       :aria-label="item.canManage ? t('plants.watering.forPlant', { name: item.name }) : undefined"
       :aria-describedby="item.water && item.canManage ? `${id}-water-${item.id}` : undefined"
       @click="item.canManage && emit('form', { plantId: item.id, kind: 'watering' })">
       <AppIcon name="water" />
       <span>
        {{ t('plants.watering.needed') }}
        <span v-if="item.water" :id="`${id}-water-${item.id}`" class="task-deadline">
         <strong>{{ item.water.label }}</strong>
         <time :datetime="item.water.time">{{ t(item.water.dateLabel, { date: formatDateTime(item.water.time, locale) }) }}</time>
        </span>
       </span>
      </component>
      <component v-if="item.stage" :is="item.canManage && item.stage.id ? 'button' : 'span'" class="plant-task" :data-delay="item.stage.level"
       :type="item.canManage && item.stage.id ? 'button' : undefined" :disabled="busy || undefined"
       :aria-label="item.canManage && item.stage.id ? t('plants.actionFor', { action: item.stage.label, name: item.name }) : undefined"
       :aria-describedby="item.canManage && item.stage.id ? `${id}-stage-${item.id}` : undefined"
       @click="item.canManage && item.stage.id && emit('form', { plantId: item.id, kind: 'stage', action: item.stage.id })">
       <AppIcon :name="item.stage.icon" />
       <span>
        {{ item.stage.label }}
        <span :id="`${id}-stage-${item.id}`" class="task-deadline">
         <time :datetime="item.stage.dueAt">{{ t('notifications.inbox.deadline', { date: formatDateTime(item.stage.dueAt, locale) }) }}</time>
         <strong>{{ item.stage.days ? t('collection.overdueDays', item.stage.days) : t('collection.overdue') }}</strong>
        </span>
       </span>
      </component>
     </div>
     <ListActionButton v-if="!current" class="snooze" icon="clock" :label="t('notifications.inbox.snooze', { name: item.name })" :disabled="busy" @click="emit('snooze', item)" />
    </li>
   </ul>
  </section>
  <nav v-if="current" class="round-controls" :aria-label="t('notifications.inbox.round')">
   <Button :disabled="busy || position <= 1" :aria-label="t('notifications.inbox.previousPlant')" :title="t('notifications.inbox.previousPlant')" @click="emit('step', -1)">
    <template #icon><AppIcon name="arrowLeft" /></template>
   </Button>
   <Button :disabled="busy" :aria-label="t('notifications.inbox.snooze', { name: current.name })" @click="emit('snooze', current)">
    <template #icon><AppIcon name="clock" /></template>{{ t('notifications.inbox.snoozeShort') }}
   </Button>
   <Button :disabled="busy || position >= actions.total" :aria-label="t('notifications.inbox.nextPlant')" :title="t('notifications.inbox.nextPlant')" @click="emit('step', 1)">
    <template #icon><AppIcon name="arrow" /></template>
   </Button>
  </nav>
  <CollectionPagination v-else-if="actions.lastPage > 1" :page="actions.page" :last-page="actions.lastPage" :total="actions.total" :label="t('notifications.inbox.actionsDue')" :disabled="busy" @page="emit('page', $event)" />
 </section>
</template>

<style scoped>
.inbox-actions { container: inbox / inline-size; display: grid; gap: var(--ui-content-gap); grid-template-columns: minmax(0, 1fr); }
.reminder-toolbar, .reminder-toolbar > div, .reminder-toolbar button, .reminder-group { display: flex; align-items: center; gap: var(--space-2); }
.reminder-toolbar { justify-content: space-between; flex-wrap: wrap; }
.plant-count { margin-inline-start: var(--space-2); padding-inline-start: var(--space-2); border-inline-start: 1px solid var(--theme-border); font-size: .76rem; color: var(--theme-muted); }
.reminder-toolbar > div { background: var(--theme-subtle); padding: var(--space-1); border-radius: .65rem; gap: var(--space-1); }
.reminder-toolbar button { font: inherit; font-size: .78rem; padding: var(--space-2); border: 0; border-radius: .5rem; color: var(--theme-muted); background: transparent; cursor: pointer; }
.reminder-toolbar button[aria-pressed="true"] { background: var(--theme-surface); color: var(--theme-text); box-shadow: 0 0 0 1px var(--theme-border); }
.reminder-toolbar svg, .reminder-group svg { width: .95rem; height: .95rem; }
.reminder-group { border-radius: .55rem; background: var(--theme-subtle); font-size: .8rem; margin: 0; padding: var(--space-2) var(--space-3); }
.reminder-group[data-severity="overdue"] svg { color: var(--theme-danger); }
.inbox-action-list { margin: var(--space-1) 0 0; padding: 0; list-style: none; }
.inbox-action-list li + li { border-top: 1px solid var(--theme-border); }
.inbox-action-list li {
 position: relative; display: grid; grid-template-columns: minmax(0, 4fr) minmax(0, 5fr) auto; gap: var(--ui-content-gap); align-items: center;
 padding: var(--space-3); color: var(--theme-text); line-height: 1.4; overflow-wrap: anywhere;
}
.inbox-action-link { display: grid; gap: var(--space-1); min-width: 0; color: inherit; text-decoration: none; }
.inbox-action-link::after { content: ''; position: absolute; inset: 0; border-radius: .55rem; }
.inbox-action-link:hover strong { color: var(--theme-accent); }
.inbox-action-link strong { font-size: .88rem; font-weight: 650; }
.inbox-action-link .location-trail { color: var(--theme-muted); font-size: .72rem; }
.inbox-chevron { width: .9rem; height: .9rem; vertical-align: middle; margin-left: var(--space-1); color: var(--theme-muted); transform: rotate(-90deg); }
.plant-tasks { display: grid; min-width: 0; gap: var(--space-2); }
.plant-task {
 --tone: var(--theme-action-water);
 display: flex; align-items: center; gap: var(--space-2); font: inherit; font-size: .8rem; font-weight: 550; color: inherit;
}
button.plant-task, .inbox-action-list .snooze { position: relative; }
button.plant-task {
 padding: var(--space-1-5); text-align: start; cursor: pointer; border: 1px solid color-mix(in srgb, var(--tone) 30%, var(--theme-border)); border-radius: .55rem;
 background: color-mix(in srgb, var(--tone) 5%, var(--theme-surface));
}
button.plant-task:is(:hover, :focus-visible) { border-color: var(--tone); }
.plant-task[data-delay="warning"] { --tone: var(--theme-warning); }
.plant-task[data-delay="danger"] { --tone: var(--theme-danger); }
.plant-task > svg {
 flex: none; width: 1rem; height: 1rem; padding: .375rem; box-sizing: content-box; border-radius: .55rem;
 background: color-mix(in srgb, var(--tone) 12%, transparent); color: var(--tone);
}
.task-deadline { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-1) var(--space-2); margin-top: .15rem; color: var(--theme-muted); font-size: .72rem; font-weight: 400; }
.task-deadline strong { color: var(--tone); font-weight: 650; }
.round-heading { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: var(--space-2); }
.round-position { color: var(--theme-muted); font-size: .78rem; font-variant-numeric: tabular-nums; }
.round-mode .inbox-action-list li { grid-template-columns: minmax(0, 1fr); gap: var(--ui-content-gap); padding: 0; }
.round-mode .inbox-action-link strong { font-size: 1.08rem; }
.round-mode .inbox-action-link .location-trail, .round-mode .task-deadline { font-size: .8rem; }
.round-mode .plant-task { font-size: .92rem; padding: var(--space-3); gap: var(--space-3); }
.round-mode .task-deadline { display: grid; }
.round-controls { display: grid; width: min(100%, 22rem); justify-self: center; grid-template-columns: 2.75rem minmax(0, 1fr) 2.75rem; gap: var(--space-2); }
.round-mode .round-controls .n-button { min-height: 2.75rem; padding-inline: var(--space-1); }
@media (pointer: coarse) {
 .inbox-actions .reminder-toolbar button, .round-mode .round-heading .n-button { min-height: 2.75rem; }
}
@container inbox (max-width: 24rem) {
 .reminder-toolbar > * { width: 100%; }
 .reminder-toolbar button { flex: 1; justify-content: center; }
 .round-heading { gap: var(--space-1); }
}
@container inbox (max-width: 35rem) {
 .inbox-action-list li { grid-template-columns: minmax(0, 1fr) auto; padding-inline: var(--space-1-5); gap: var(--space-2); }
 .plant-tasks { grid-column: 1 / -1; }
 .inbox-action-list .snooze { grid-column: 2; grid-row: 1; }
}
</style>
