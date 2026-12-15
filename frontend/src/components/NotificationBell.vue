<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onMounted, onUnmounted, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton as Button, NTabPane } from 'naive-ui';
import AppIcon from './AppIcon.vue';
import AppTabs from './AppTabs.vue';
import { useCollectionSort } from '../lib/collection-sorting';
import { useFeedback } from '../lib/feedback';
import DetailDialog from './DetailDialog.vue';
import ListActionButton from './ListActionButton.vue';
import { ApiError } from '../api/auth';
import { notificationsApi, type InboxNotification, type InboxPlantActions, type PlantReminder, type ReminderForm, type ReminderGrouping } from '../api/notifications';
import { formatDateTime } from '../lib/date-time';
import en from '../locales/en/notifications.json';
import fr from '../locales/fr/notifications.json';
const EquipmentCare = defineAsyncComponent(() => import('./EquipmentCare.vue'));
const PlantRegistry = defineAsyncComponent(() => import('../pages/culture/PlantRegistry.vue'));
const NotificationPlantActions = defineAsyncComponent(() => import('./NotificationPlantActions.vue'));
defineProps<{ disabled?: boolean }>();
const emit = defineEmits<{ opened: []; closed: []; select: [panel: 'alerts' | 'notifications']; accessLost: [cause: ApiError] }>();
const { t, locale, mergeLocaleMessage } = useI18n({ useScope: 'global' });
mergeLocaleMessage('en', { notifications: en }); mergeLocaleMessage('fr', { notifications: fr });
const opened = ref(false); const loading = ref(false); const marking = ref(false); const error = ref('');
const unread = ref(0); const items = ref<InboxNotification[]>([]); const through = ref(''); const page = ref(1); const lastPage = ref(1);
const emptyActions: InboxPlantActions = { total: 0, page: 1, offset: 0, lastPage: 1, items: [] };
const actions = ref(emptyActions);
const tab = ref<'actions' | 'alerts'>('alerts');
const grouping = useCollectionSort('inbox', ['urgency', 'location']);
const form = ref<ReminderForm | null>(null);
const roundIndex = ref<number | null>(null);
const feedback = useFeedback();
const busy = computed(() => loading.value || marking.value);
let chooseTab = false;
const maintenanceDue = ref(0);
const actionCount = computed(() => actions.value.total + maintenanceDue.value);
const badgeCount = computed(() => unread.value + actionCount.value);
const bellLabel = computed(() => {
 const label = actions.value.total
  ? t('notifications.inbox.openWithActions', {
     actions: t('notifications.inbox.plantsDue', actions.value.total),
     unread: t('notifications.inbox.unread', unread.value),
    })
  : unread.value ? t('notifications.inbox.openUnread', unread.value) : t('notifications.inbox.open');
 return maintenanceDue.value ? [label, t('followUp.reminders'), maintenanceDue.value].join(' · ') : label;
});
let active = true; let sequence = 0; let timer: ReturnType<typeof setInterval> | undefined;
function setActions(next: InboxPlantActions, direction?: -1 | 1) {
 const index = roundIndex.value;
 if (index !== null) {
  if (!next.items.length) roundIndex.value = null;
  else if (direction) roundIndex.value = direction === 1 ? 0 : next.items.length - 1;
  else {
   // Keep the current plant while it has work left. A completed or snoozed plant
   // drops out of the server page, moving the next reminder into its position.
   const id = actions.value.items[index]?.id;
   const retained = next.items.findIndex(item => item.id === id);
   roundIndex.value = retained >= 0 ? retained : Math.min(index, next.items.length - 1);
  }
 }
 actions.value = next;
}
function stepRound(direction: -1 | 1) {
 if (roundIndex.value === null || busy.value) return;
 const target = roundIndex.value + direction;
 if (target >= 0 && target < actions.value.items.length) roundIndex.value = target;
 else {
  const next = actions.value.page + direction;
  if (next >= 1 && next <= actions.value.lastPage) void refresh(page.value, false, next, direction);
 }
}
async function refresh(target = page.value, summary = !opened.value, actionPage = actions.value.page, direction?: -1 | 1) {
 if (marking.value) return;
 const current = ++sequence; if (!summary) { loading.value = true; error.value = ''; }
 try {
  const result = await notificationsApi.inbox(target, summary, actionPage, grouping.value);
  if (!active || current !== sequence) return;
  unread.value = result.unreadCount ?? 0;
  maintenanceDue.value = result.maintenanceDue ?? 0;
  if (summary) actions.value = { ...actions.value, total: result.actions?.total ?? 0 };
  else setActions(result.actions ?? emptyActions, direction);
  if (!summary && chooseTab) { tab.value = actionCount.value ? 'actions' : 'alerts'; chooseTab = false; }
  if (!summary) { items.value = result.items ?? []; through.value = result.readThrough ?? ''; page.value = result.page ?? 1; lastPage.value = result.lastPage ?? 1; }
 } catch (cause) {
  if (!active || current !== sequence) return;
  if (!summary) error.value = 'auth.errors.requestFailed';
  if (cause instanceof ApiError && [401, 403].includes(cause.status)) emit('accessLost', cause);
 } finally { if (active && current === sequence) loading.value = false; }
}
function open(event: MouseEvent) {
 // Safari does not focus a button when clicked. The dialog restores its opener.
 if (event.currentTarget instanceof HTMLButtonElement) event.currentTarget.focus({ preventScroll: true });
 chooseTab = true; opened.value = true; emit('opened'); void refresh(1, false, 1);
}
function close() { if (marking.value || form.value) return; roundIndex.value = null; opened.value = false; sequence++; loading.value = false; void nextTick(() => emit('closed')); }
function select(panel: 'alerts' | 'notifications') { close(); emit('select', panel); }
function regroup(group: ReminderGrouping) {
 if (busy.value || group === grouping.value) return;
 grouping.value = group;
 void refresh(page.value, false, 1);
}
function closeForm() { form.value = null; void refresh(); }
async function updateInbox(reminder?: PlantReminder) {
 if (busy.value || (!reminder && !through.value)) return;
 marking.value = true; error.value = '';
 try {
  if (reminder) {
   await notificationsApi.snooze(reminder);
   if (active) feedback.success(t('notifications.inbox.snoozed', { name: reminder.name }));
  } else await notificationsApi.readInbox(through.value);
  marking.value = false;
  if (active) await refresh();
 }
 catch (cause) { if (active) { error.value = 'auth.errors.requestFailed'; if (cause instanceof ApiError && [401, 403].includes(cause.status)) emit('accessLost', cause); } }
 finally { if (active) marking.value = false; }
}
function poll() { if (document.visibilityState === 'visible' && !form.value && !busy.value) void refresh(); }
onMounted(() => { void refresh(1, true); timer = setInterval(poll, 60000); document.addEventListener('visibilitychange', poll); });
onUnmounted(() => { active = false; sequence++; clearInterval(timer); document.removeEventListener('visibilitychange', poll); });
</script>
<template><button type="button" class="notification-bell" data-testid="notification-bell" :disabled="disabled" :title="t('notifications.inbox.open')" :aria-label="bellLabel" aria-haspopup="dialog" :aria-expanded="opened" @click="open"><AppIcon name="bell" /><span v-if="badgeCount" class="notification-badge" aria-hidden="true">{{ badgeCount > 99 ? '99+' : badgeCount }}</span></button>
 <DetailDialog v-if="opened" module icon="bell" :title="t('notifications.inbox.title')" :close-label="t('notifications.inbox.close')" :busy="marking" :error="error ? t(error) : ''" @close="close">
  <ListActionButton v-if="error" icon="refresh" :label="t('actions.retry')" :loading="loading" :disabled="marking" @click="refresh()" />
  <p v-if="loading && !items.length && !actions.items.length" role="status">{{ t('auth.loading') }}</p>
  <AppTabs v-else-if="!error || items.length || actions.items.length" v-model:value="tab" class="inbox-tabs" type="bar" :aria-label="t('notifications.inbox.title')"
   :theme-overrides="{ tabPaddingMediumBar: 'var(--space-2) var(--space-1)', tabGapMediumBar: 'var(--space-2)' }">
   <NTabPane name="actions">
    <template #tab><AppIcon name="calendar" />{{ t('notifications.inbox.actions') }}<span class="tab-count">{{ actionCount }}</span></template>
    <EquipmentCare v-if="maintenanceDue" :key="maintenanceDue" @open="close" />
    <NotificationPlantActions v-if="actions.items.length" :actions="actions" :busy="busy" :grouping="grouping"
     :round-index="roundIndex" @round="roundIndex = $event ? 0 : null" @step="stepRound"
     @page="refresh(page, false, $event)" @open="close" @group="regroup" @form="form = $event" @snooze="updateInbox" />
    <div v-else-if="!maintenanceDue" class="resource-empty" role="status"><AppIcon name="calendar" /><span>{{ t('notifications.inbox.noActions') }}</span></div>
   </NTabPane>
   <NTabPane name="alerts">
    <template #tab><AppIcon name="bell" />{{ t('workspaces.tabs.alerts') }}<span class="tab-count">{{ unread }}</span></template>
    <div v-if="!items.length" class="resource-empty" role="status"><AppIcon name="bell" /><span>{{ t(actionCount ? 'notifications.inbox.noAlerts' : 'notifications.inbox.empty') }}</span></div>
    <section v-else class="inbox-alerts">
   <div class="inbox-toolbar">
    <span class="inbox-count">{{ t('notifications.inbox.unread', unread) }}</span>
    <Button class="compact-action" type="default" :loading="marking" :disabled="loading || !unread || !through" @click="updateInbox()"
     :aria-label="t('notifications.inbox.markRead')" :title="t('notifications.inbox.markRead')">
     <template #icon><AppIcon name="check" /></template>
     {{ t('notifications.inbox.markRead') }}
    </Button>
   </div>
   <ul class="inbox-items"><li v-for="item in items" :key="item.id" :class="{ unread: item.unread }"><AppIcon :name="item.event === 'recovered' ? 'shield' : 'bell'" /><div><div class="inbox-item-heading"><strong>{{ item.name }}</strong><span v-if="item.unread" class="inbox-new">{{ t('notifications.inbox.new') }}</span></div><p>{{ t(`notifications.events.${item.event}`) }} · {{ t(`notifications.severity.${item.severity}`) }}<template v-if="item.sensorName"> · {{ item.sensorName }}</template></p><time :datetime="item.occurredAt">{{ formatDateTime(item.occurredAt, locale) }}</time></div></li></ul>
   <nav v-if="lastPage > 1" class="inbox-pagination" :aria-label="t('notifications.historyPagination')"><Button type="default" :disabled="loading || marking || page <= 1" @click="refresh(page - 1, false)"><template #icon><AppIcon name="arrowLeft" /></template><span>{{ t('notifications.previous') }}</span></Button><span>{{ t('notifications.page', { current: page, total: lastPage }) }}</span><Button type="default" :disabled="loading || marking || page >= lastPage" @click="refresh(page + 1, false)"><template #icon><AppIcon name="arrow" /></template><span>{{ t('notifications.next') }}</span></Button></nav>
    </section>
   </NTabPane>
  </AppTabs>
  <PlantRegistry v-if="form" detail-only :can-manage="false" :initial-plant-id="form.plantId" :initial-action="form.kind"
   :expected-action="form.kind === 'stage' ? form.action : undefined" @close="closeForm" @access-lost="emit('accessLost', $event)" />
  <div v-if="tab !== 'actions' || roundIndex === null" class="inbox-footer">
   <Button :disabled="marking" @click="select('alerts')" type="primary">
    <template #icon><AppIcon name="bell" /></template>{{ t('notifications.inbox.alerts') }}
   </Button>
   <Button class="compact-action" type="default" :disabled="marking" @click="select('notifications')"
    :aria-label="t('notifications.inbox.settings')" :title="t('notifications.inbox.settings')">
    <template #icon><AppIcon name="settings" /></template>{{ t('notifications.inbox.settings') }}
   </Button>
  </div>
 </DetailDialog>
</template>
<style scoped>
.notification-bell { position: relative; display: inline-grid; place-items: center; flex-shrink: 0; width: 2.25rem; height: 2.25rem; border: 0; border-radius: .55rem; background: transparent; color: var(--theme-text, #173e32); cursor: pointer; }
.notification-bell:hover { background: var(--theme-subtle, #f2f6f1); }.notification-bell > svg { width: 1.2rem; height: 1.2rem; }.notification-bell:focus-visible { outline: 2px solid var(--theme-focus, #63834d); outline-offset: 2px; }.notification-bell:disabled { opacity: .5; cursor: wait; }
.notification-badge { position: absolute; top: -.15rem; right: -.2rem; display: grid; place-items: center; min-width: 1.05rem; height: 1.05rem; padding: 0 var(--space-1); border-radius: 1rem; background: var(--theme-danger, #b74545); color: var(--theme-accent-text); font-size: .6rem; line-height: 1; font-weight: 700; }
.inbox-toolbar, .inbox-item-heading, .inbox-pagination, .inbox-footer { display: flex; align-items: center; gap: var(--space-2); flex-wrap: wrap; }
.inbox-alerts, .inbox-footer { container: inbox-controls / inline-size; }
.inbox-toolbar { margin-bottom: var(--space-2); }
.inbox-tabs { min-width: 0; }
.tab-count { display: inline-block; border-radius: 1rem; padding: .12rem .45rem; line-height: 1.3; font-size: .75rem; background: var(--theme-subtle); font-variant-numeric: tabular-nums; }
.inbox-tabs :deep([aria-selected="true"] .tab-count) { background: color-mix(in srgb, currentColor 14%, transparent); }
@media (max-width: 24rem) {
 .inbox-tabs :deep(.n-tabs-tab__label) { gap: var(--space-1); font-size: .78rem; }
 .tab-count { padding-inline: var(--space-1); }
}
.inbox-count { font-size: .75rem; color: var(--theme-muted); }
.inbox-toolbar .compact-action { margin-inline-start: auto; }
@container inbox-controls (max-width: 24rem) {
 :is(.inbox-toolbar, .inbox-footer) .compact-action { width: 2.25rem; padding: 0; gap: 0; }
 .compact-action :deep(.n-button__icon) { margin: 0; }
 .compact-action :deep(.n-button__content) { display: none; }
}
.inbox-items { display: grid; gap: var(--space-2); margin: 0; padding: 0; list-style: none; }.inbox-items > li { display: flex; align-items: flex-start; gap: var(--space-3); padding: var(--space-3); border: 1px solid var(--theme-border, #e1e8dc); border-radius: .75rem; }.inbox-items > li.unread { background: var(--theme-subtle, #f3f7ee); }.inbox-items > li > svg { width: 1.15rem; height: 1.15rem; flex-shrink: 0; margin-top: var(--space-0-5); }.inbox-items > li > div { min-width: 0; flex: 1; }.inbox-item-heading strong { overflow-wrap: anywhere; font-size: .85rem; }.inbox-items p, .inbox-items time { color: var(--theme-muted, #63745e); font-size: .75rem; line-height: 1.5; }.inbox-items p { margin: var(--space-1) 0; }.inbox-new { color: var(--theme-success, #52723e); font-size: .65rem; font-weight: 650; }.inbox-empty { text-align: center; color: var(--theme-muted, #63745e); padding: var(--space-8) var(--space-4); }.inbox-pagination { justify-content: space-between; margin-top: var(--ui-content-gap); font-size: .75rem; }.inbox-footer { justify-content: flex-end; padding-top: var(--ui-content-gap); border-top: 1px solid var(--theme-border, #e1e8dc); }
</style>
