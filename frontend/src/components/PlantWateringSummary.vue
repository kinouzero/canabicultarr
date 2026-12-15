<script setup lang="ts">
import { computed } from 'vue';
import { useI18n } from 'vue-i18n';
import type { WateringState } from '../api/plants';
import { formatDateTime } from '../lib/date-time';
import AppIcon from './AppIcon.vue';

const props = defineProps<{ watering: WateringState; compact?: boolean }>();
const showNext = computed(() => props.watering.showFertilizerHint !== false || props.watering.status === 'flush');
const { t, locale, n } = useI18n();
function choice(withProducts: boolean | null) {
 if (withProducts === null) return t('plants.watering.pending');
 return t(withProducts ? 'plants.watering.with' : 'plants.watering.without');
}
</script>

<template>
 <section v-if="watering.status !== 'unavailable' && (!compact || watering.last || showNext)"
  :class="compact ? 'card-watering' : 'plant-watering'" :aria-label="t('plants.watering.title')">
  <dl>
   <div v-if="!compact || watering.last" :data-testid="compact ? 'card-last-watering' : 'plant-last-watering'">
    <dt><AppIcon name="clock" />{{ t('plants.watering.last') }}</dt>
    <dd v-if="watering.last">
     <time :datetime="watering.last.occurredAt">{{ formatDateTime(watering.last.occurredAt, locale) }}</time>
     <small v-if="watering.showFertilizerHint !== false">{{ choice(watering.last.withProducts) }}</small>
    </dd>
    <dd v-else>{{ t('plants.watering.none') }}</dd>
   </div>
   <div v-if="showNext" :data-testid="compact ? 'card-next-watering' : 'plant-next-watering'">
    <dt><AppIcon name="water" />{{ t('plants.watering.next') }}</dt>
    <dd><template v-if="watering.showFertilizerHint !== false">{{ choice(watering.nextWithProducts) }}</template>
     <small v-if="watering.status === 'flush'">{{ t('plants.watering.flush') }}</small>
    </dd>
   </div>
   <div v-if="!compact && watering.need?.measurement" class="watering-context">
    <dt><AppIcon name="humidity" />{{ t('plants.wateringMoisture') }}</dt>
    <dd>{{ n(watering.need.measurement.percent, { maximumFractionDigits: 1 }) }} %
     <small v-if="watering.need.moistureThreshold != null">{{ t('plants.wateringThreshold', { threshold: n(watering.need.moistureThreshold) }) }}</small>
    </dd>
   </div>
   <div v-else-if="!compact && watering.need?.timerDueAt && !watering.need.needed" class="watering-context">
    <dt><AppIcon name="bell" />{{ t('plants.wateringTimer') }}</dt>
    <dd><time :datetime="watering.need.timerDueAt">{{ formatDateTime(watering.need.timerDueAt, locale) }}</time></dd>
   </div>
  </dl>
 </section>
</template>

<style scoped>
.plant-watering {
 margin-top: var(--ui-content-gap);
 padding: var(--space-3);
 background: var(--theme-subtle);
 border-radius: .75rem;
}
dl {
 display: flex;
 flex-wrap: wrap;
 gap: var(--space-3);
 margin: 0;
 font-size: .75rem;
 line-height: 1.4;
}
dl > div { flex: 1 1 7.25rem; display: grid; align-content: start; gap: var(--space-1); min-width: 0; }
dt, small { color: var(--theme-muted); font-weight: 400; font-size: .69rem; }
dt { display: flex; align-items: center; gap: var(--space-1-5); }
dt svg { margin: 0; align-self: center; color: var(--theme-accent); }
dd { margin: 0; color: var(--theme-text); font-weight: 600; }
small { display: block; margin-top: var(--space-0-5); }
.watering-context {
 flex-basis: 100%;
 display: flex;
 flex-wrap: wrap;
 align-items: center;
 gap: var(--space-1) var(--space-3);
 padding-top: var(--space-2);
 border-top: 1px solid var(--theme-border);
}
.watering-context dd { display: flex; align-items: baseline; gap: var(--space-2); margin-inline-start: auto; }
</style>
