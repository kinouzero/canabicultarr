<script setup lang="ts">
import { ref } from 'vue';
import { useI18n } from 'vue-i18n';
import type { DiagnosticSource } from '../api/sourceDiagnostics';
import { formatDateTime } from '../lib/date-time';
import { useActivityPage } from '../lib/activity-page';
import ActivityList from './ActivityList.vue';
import DetailDialog from './DetailDialog.vue';
import ListActionButton from './ListActionButton.vue';
import AppIcon from './AppIcon.vue';
const props = defineProps<{ source: DiagnosticSource }>();
const { t, locale } = useI18n();
const open = ref(false);
const feed = useActivityPage<{ id: number; start: string; end: string | null; reason: string; failures: number }>(() =>
 open.value ? 'integrations/sources/' + props.source.kind + '/' + props.source.id + '/interruptions' : null);
</script>
<template>
 <ListActionButton icon="clock" :label="t('followUp.outages') + ' · ' + source.sensorName" @click="open = true" />
 <DetailDialog v-if="open" module icon="clock" :title="t('followUp.outages')" :close-label="t('actions.close')" @close="open = false">
  <h3>{{ source.sensorName }}</h3>
  <ActivityList :feed="feed" v-slot="{ row }">
   <AppIcon :name="row.end ? 'check' : 'warning'" />
   <div class="activity-main">
    <strong>{{ t('followUp.' + (row.reason === 'conflict' ? 'outageConflict' : row.reason)) }}</strong>
    <span>{{ formatDateTime(row.start,locale) }} → {{ row.end ? formatDateTime(row.end,locale) : t('followUp.ongoing') }}</span>
    <small>{{ t('followUp.failures', { n: row.failures }) }}</small>
   </div>
  </ActivityList>
 </DetailDialog>
</template>
