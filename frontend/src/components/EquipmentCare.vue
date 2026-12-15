<script setup lang="ts">
import { ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton } from 'naive-ui';
import { apiRequest, ApiError } from '../api/auth';
import { formatDateTime, instanceDateInput, instanceDate } from '../lib/date-time';
import { useActivityPage } from '../lib/activity-page';
import ActivityList from './ActivityList.vue';
import DisclosureSummary from './DisclosureSummary.vue';
import { useRememberDisclosure } from '../lib/disclosure-preferences';
import ListActionButton from './ListActionButton.vue';
import AppIcon from './AppIcon.vue';

interface Task {
 id: string; asset_id: string; asset: string; version: number; title: string; due_on: string; due: boolean; repeat_days: number | null;
}
const vRememberDisclosure = useRememberDisclosure('EquipmentCare');
const props = defineProps<{ assetId?: string; canManage?: boolean }>();
const emit = defineEmits<{ open: [] }>();
const { t, locale } = useI18n();
const expanded = ref(!props.assetId);
const history = ref(false);
const busy = ref(false);
const message = ref('');
const edit = ref<Task | 'new' | null>(null);
const title = ref('');
const date = ref('');
const repeat = ref<number | ''>('');
const base = () => 'assets/' + props.assetId + '/maintenance';
const feed = useActivityPage<Task>(() => !props.assetId ? 'assets/maintenance-due' : expanded.value && !history.value ? base() : null);
const log = useActivityPage<{ id: number; at: string; due_on: string | null; title: string; action: 'plan'|'postpone'|'complete'|'cancel' }>(() => expanded.value && history.value ? base() + '/history' : null);
const labels = { plan: 'planned', complete: 'completed', postpone: 'postponed', cancel: 'cancelled' };
function day(value: string) { return formatDateTime(instanceDate(value + 'T12:00:00'),locale.value,'date'); }
function begin(task?: Task) {
 message.value = '';
 edit.value = task ?? 'new';
 title.value = task?.title ?? '';
 repeat.value = '';
 date.value = task ? '' : instanceDateInput(new Date()).slice(0,10);
}
async function save(action: 'plan'|'complete'|'cancel'|'postpone', task?: Task) {
 if (busy.value || !props.canManage || !props.assetId) return;
 busy.value = true; message.value = '';
 try {
  await apiRequest(base(), { action, ...(task ? {id:task.id,version:task.version} : {title:title.value.trim(),repeat_days:repeat.value || null}),
   ...(['plan','postpone'].includes(action) ? {due_on:date.value} : {}) });
  edit.value = null;
  await feed.load();
 } catch (e) {
  if (e instanceof ApiError && e.status === 409) {
   edit.value = null; message.value = 'concurrent'; await feed.load();
  } else message.value = action === 'postpone' && e instanceof ApiError && e.status === 422 ? 'dateError' : 'saveError';
 } finally { busy.value = false; }
}
</script>
<template>
 <details v-if="assetId" class="equipment-care" v-remember-disclosure="assetId + ':maintenance'" @toggle="expanded = ($event.target as HTMLDetailsElement).open">
  <DisclosureSummary icon="calendar">{{ t('followUp.maintenanceTitle') }}</DisclosureSummary>
  <div class="care-actions">
   <NButton size="small" :disabled="busy" @click="history = !history; edit = null; message = ''">
    <template #icon><AppIcon :name="history ? 'calendar' : 'clock'" /></template>{{ t(history ? 'followUp.scheduled' : 'followUp.history') }}
   </NButton>
   <NButton v-if="canManage && !history" size="small" :disabled="busy" @click="begin()"><template #icon><AppIcon name="plus" /></template>{{ t('followUp.plan') }}</NButton>
  </div>
  <p v-if="message" role="alert">{{ t('followUp.' + message) }}</p>
  <form v-if="edit" class="care-form" @submit.prevent="edit === 'new' ? save('plan') : save('postpone', edit)">
   <label v-if="edit === 'new'">{{ t('followUp.task') }}<input v-model="title" type="text" required maxlength="120"></label>
   <strong v-else>{{ edit.title }}</strong>
   <label>{{ t('followUp.due') }}<input v-model="date" type="date" required></label>
   <label v-if="edit === 'new'">{{ t('followUp.repeat') }}<input v-model.number="repeat" type="number" min="1" max="3650" step="1"></label>
   <div class="care-actions">
    <NButton attr-type="submit" type="primary" size="small" :disabled="!title.trim() || !date" :loading="busy"><template #icon><AppIcon name="check" /></template>{{ t(edit === 'new' ? 'followUp.plan' : 'followUp.postpone') }}</NButton>
    <ListActionButton icon="close" :label="t('actions.close')" :disabled="busy" @click="edit = null" />
   </div>
  </form>
  <ActivityList v-if="history" :feed="log" v-slot="{ row }">
   <div class="activity-main">
    <strong>{{ row.title }} · {{ t('followUp.' + labels[row.action]) }}</strong>
    <small>{{ formatDateTime(row.at,locale) }} <template v-if="row.due_on">→ {{ day(row.due_on) }}</template></small>
   </div>
  </ActivityList>
  <ActivityList v-else :feed="feed" v-slot="{ row }">
   <AppIcon :name="row.due ? 'warning' : 'calendar'" />
   <div class="activity-main"><strong>{{ row.title }}</strong><small>{{ t(row.due ? 'followUp.dueNow' : 'followUp.due') }} · {{ day(row.due_on) }}</small></div>
   <template v-if="canManage && !edit">
    <ListActionButton icon="check" :label="t('followUp.complete')" :disabled="busy" @click="save('complete', row)" />
    <ListActionButton icon="calendar" :label="t('followUp.postpone')" :disabled="busy" @click="begin(row)" />
    <ListActionButton icon="close" :label="t('followUp.cancel')" :disabled="busy" @click="save('cancel', row)" />
   </template>
  </ActivityList>
 </details>
 <section v-else-if="feed.failed.value || feed.result.value?.total" class="equipment-care">
  <h3>{{ t('followUp.reminders') }}<template v-if="feed.result.value"> · {{ feed.result.value.total }}</template></h3>
  <ActivityList :feed="feed" v-slot="{ row }">
   <AppIcon name="calendar" />
   <div class="activity-main">
    <RouterLink :to="{path:'/hardware',query:{asset:row.asset_id}}" @click="emit('open')">{{ row.asset }} · {{ row.title }}</RouterLink>
    <small>{{ day(row.due_on) }}</small>
   </div>
  </ActivityList>
 </section>
</template>
<style scoped>
.equipment-care { min-width: 0; }
.care-actions { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-2); margin: var(--space-2) 0; }
.care-form { display: grid; grid-template-columns: repeat(auto-fit,minmax(min(100%,12rem),1fr)); align-items: end; gap: var(--space-2); padding: var(--space-3) 0; }
.care-form label { display: grid; gap: var(--space-1); font-size: .82rem; }
.care-form .care-actions { margin: 0; }
</style>
