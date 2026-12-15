<script setup lang="ts">
import { computed } from 'vue';
import { actionDelay } from '../lib/action-delay';
import AppIcon from './AppIcon.vue';
import '../styles/expected-actions.css';
import { useI18n } from 'vue-i18n';
import type { WateringNeed } from '../api/plants';
const props = defineProps<{ need?: WateringNeed }>();
const delay = computed(() => actionDelay(props.need?.timerDueAt));
const { t, locale } = useI18n();
const number = (value: number) => new Intl.NumberFormat(locale.value, { maximumFractionDigits: 2 }).format(value);
</script>
<template>
 <span v-if="need?.needed" class="watering-needed expected-action" :data-delay="delay.level" data-testid="watering-needed">
  <AppIcon class="expected-action-icon" name="water" />
  <span class="expected-action-content"><strong>{{ t('plants.watering.needed') }}</strong>
   <small v-if="need.reason === 'moisture' && need.measurement">{{ t('plants.watering.lowMoisture', { percent: number(need.measurement.percent), threshold: number(need.moistureThreshold ?? 35) }) }}</small>
   <small v-else-if="need.alertDays != null">{{ t('plants.watering.elapsed', { days: need.alertDays }) }}</small>
  </span>
  <span v-if="delay.days" class="expected-action-status">{{ t('collection.overdueDays', delay.days) }}</span>
 </span>
</template>
