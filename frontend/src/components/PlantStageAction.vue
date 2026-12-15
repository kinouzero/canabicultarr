<script setup lang="ts">
import { computed } from 'vue';
import { useI18n } from 'vue-i18n';
import type { Plant } from '../api/plants';
import { stageDelay } from '../lib/action-delay';
import { formatDateTime } from '../lib/date-time';
import { actionLabel } from '../lib/lifecycle';
import { plantActionIcon } from '../lib/plant-action-icon';
import AppIcon from './AppIcon.vue';
import '../styles/expected-actions.css';

const props = defineProps<{ plant: Pick<Plant, 'phaseDueAt' | 'isOverdue'>; action: string; compact?: boolean }>();
const { t, locale } = useI18n();
const delay = computed(() => stageDelay(props.plant));
</script>

<template>
 <span v-if="compact && !delay" class="collection-table-tag">
  <AppIcon :name="plantActionIcon(action)" /><span>{{ actionLabel(action, t) }}</span>
 </span>
 <span v-else class="expected-action" :data-delay="delay?.level">
  <AppIcon class="expected-action-icon" :name="plantActionIcon(action)" />
  <span class="expected-action-content">
   <strong>{{ actionLabel(action, t) }}</strong>
   <small v-if="!compact && plant.phaseDueAt">{{ formatDateTime(plant.phaseDueAt, locale) }}</small>
  </span>
  <span v-if="delay" class="expected-action-status">{{ delay.days ? t('collection.overdueDays', delay.days) : t('collection.overdue') }}</span>
 </span>
</template>
