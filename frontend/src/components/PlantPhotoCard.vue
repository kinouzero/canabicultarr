<script setup lang="ts">
import PlantBadges from './PlantBadges.vue';
import { canConfigureChannels, plantSummaryReadings } from '../lib/plant-readings';
import { registerModuleMessages } from '../lib/locale-messages';
import { photoThumbnailUrl } from '../lib/photo-urls';
import RecordCardTitle from './RecordCardTitle.vue';
import RecordCardMedia from './RecordCardMedia.vue';
import { stageDelay } from '../lib/action-delay';
import { phaseLabel } from '../lib/lifecycle';
import { usePlantAge } from '../lib/plant-age';
import LocationTrail from './LocationTrail.vue';
import { useI18n } from 'vue-i18n';
import { computed, useId } from 'vue';
import type { PlantDashboardPage } from '../api/plants';
import { plantTitle } from '../lib/plant-title';
import PlantWateringSummary from './PlantWateringSummary.vue';
import PlantRecordActions from './PlantRecordActions.vue';
import PlantPhaseIcon from './PlantPhaseIcon.vue';
import type { ApiError } from '../api/auth';
import PlantReadings from './PlantReadings.vue';
import ChannelDisclosure from './ChannelDisclosure.vue';
import PlantExpectedActions from './PlantExpectedActions.vue';
import en from '../locales/en/plant-home.json';
import fr from '../locales/fr/plant-home.json';
import RecordCardSelection from './RecordCardSelection.vue';
import '../styles/photo-cards.css';
const props = defineProps<{ plant: PlantDashboardPage['data'][number]; loading?: boolean; compact?: boolean; registry?: boolean; selectable?: boolean; selected?: boolean }>();
const emit = defineEmits<{ select: [value: boolean]; open: []; water: []; maintenance: []; configureChannels: []; edit: []; lifecycle: []; changed: []; accessLost: [cause: ApiError] }>();
const { t, mergeLocaleMessage } = useI18n({ useScope: 'global' });
registerModuleMessages(mergeLocaleMessage, { en: { plantHome: en }, fr: { plantHome: fr } });
const { label: ageLabel, compact: ageCompact } = usePlantAge(() => props.plant);
const title = computed(() => plantTitle(props.plant));
const stageName = computed(() => phaseLabel(props.plant.phase, t));
const stageDays = computed(() => {
 const { phase, phaseStartedAt, phaseDueAt, day } = props.plant;
 if (phase === 'planned' || day == null || !phaseStartedAt || !phaseDueAt) return null;
 // Stage durations are whole calendar days, including across daylight saving changes.
 const days = Math.round((Date.parse(phaseDueAt) - Date.parse(phaseStartedAt)) / 86_400_000);
 return days > 0 ? days : null;
});
const readingsId = useId();
const configurable = computed(() => canConfigureChannels(props.plant));
const summaryReadings = computed(() => plantSummaryReadings(props.plant));
</script>
<template>
 <article class="photo-plant record-card" :data-selected="selected" :class="{ compact, 'batch-selectable': selectable && (plant.canManage || plant.canDelete) }">
  <RecordCardSelection v-if="selectable && (plant.canManage || plant.canDelete)" class="plant-batch-select" :selection="{ label: t('plants.batch.select', { name: plant.name }), checked: selected, disabled: loading, toggle: checked => emit('select', checked) }" />
  <div class="plant-card-opening">
  <button type="button" class="open-plant" :aria-describedby="summaryReadings.length ? readingsId : undefined" :aria-label="registry ? t('plants.open', { name: plant.name }) : t('plantHome.openPlant', { name: title, reference: plant.id.slice(0, 8) })" @click="emit('open')"></button>
   <RecordCardMedia v-if="!compact" class="plant-image" :src="plant.photoUrl ? photoThumbnailUrl(plant.photoUrl) : null" :empty-label="t('plantHome.noPhoto')" :error-label="t('plantHome.missingPhoto')" />
   <span class="plant-card-body">
    <RecordCardTitle :name="title" :record-id="plant.id" />
    <PlantBadges :plant="plant" />
    <LocationTrail class="card-location" :location="plant.location" />
    <span class="card-stage" :data-delay="stageDelay(plant)?.level">
     <span class="stage-heading">
      <span class="stage-name"><PlantPhaseIcon :phase="plant.phase" />{{ stageName }}</span>
      <span v-if="plant.phase !== 'planned' && ageLabel" class="stage-age" :title="ageLabel">
       {{ ageCompact }}<span v-if="stageDays" class="stage-duration"> / {{ stageDays }}</span>
      </span>
     </span>
     <progress v-if="stageDays && plant.day != null" :aria-label="stageName" :max="stageDays" :value="Math.min(plant.day, stageDays)" />
    </span>
   </span>
  </div>
  <div class="plant-card-followup">
    <PlantExpectedActions :plant="plant" />
    <PlantWateringSummary compact :watering="plant.watering" />
  </div>
  <PlantRecordActions :show-photos="false" :plant="plant" :loading="loading" @changed="emit('changed')" @access-lost="emit('accessLost', $event)" @edit="emit('edit')" @water="emit('water')" @maintenance="emit('maintenance')" @lifecycle="emit('lifecycle')" />
  <ChannelDisclosure v-if="summaryReadings.length || configurable" class="card-readings"
   :settings-label="configurable ? t('plants.measurements.configure', { name: plant.name }) : undefined"
   :disabled="loading" @configure="emit('configureChannels')">
   <PlantReadings v-if="summaryReadings.length" show-empty :context-key="`card:${plant.id}`" @access-lost="emit('accessLost', $event)"
    :id="readingsId" :readings="summaryReadings" :limit="plant.summarySensorIds == null ? 4 : 0" compact :heading-level="configurable ? 3 : 2" />
   <small v-else class="hidden-channels">{{ t('plants.measurements.selectedChannels', 0) }}</small>
  </ChannelDisclosure>
 </article>
</template>

<style scoped>
.card-readings :deep(.plant-readings) { margin-top: 0; }
.hidden-channels { display: flex; align-items: center; min-height: var(--channel-header-size); margin-inline-start: calc(var(--channel-header-size) + var(--space-2)); color: var(--theme-muted); font-size: .75rem; }
.plant-card-opening { position: relative; }
.plant-card-opening > .open-plant { position: absolute; inset: 0; z-index: 1; }
.card-stage { display: grid; gap: var(--space-1-5); margin-top: var(--record-card-gap); }
.stage-heading, .stage-name { display: flex; align-items: center; gap: var(--space-1-5); }
.stage-heading { justify-content: space-between; font-size: .75rem; line-height: 1.4; font-weight: 650; }
.stage-name { min-width: 0; overflow-wrap: anywhere; }
.stage-name :deep(svg) { color: var(--delay-color, var(--theme-accent)); width: 1rem; height: 1rem; }
.stage-age { flex-shrink: 0; font-size: .7rem; font-variant-numeric: tabular-nums; }
.stage-duration { color: var(--delay-color, var(--theme-muted)); font-weight: 500; }
.card-stage[data-delay] :is(.stage-heading, progress) { color: var(--delay-color); }
.card-stage progress {
 appearance: none; overflow: hidden; width: 100%; height: .3rem; border: 0; border-radius: 1rem;
 background: var(--theme-border); color: var(--theme-accent);
}
.card-stage progress::-webkit-progress-bar { background: transparent; border-radius: inherit; }
.card-stage progress::-webkit-progress-value { background: currentColor; border-radius: 1rem; }
.card-stage progress::-moz-progress-bar { background: currentColor; border-radius: 1rem; }
.photo-plant { container: plant-card / inline-size; }
.batch-selectable { position: relative; }
.compact.batch-selectable .plant-batch-select { top: var(--record-card-space); inset-inline-start: var(--record-card-space); }
.compact.batch-selectable .record-card-title-row { min-height: 1.5rem; padding-inline-start: 2rem; }
.plant-batch-select { position: absolute; top: .75rem; inset-inline-start: .75rem; z-index: 2; }
.batch-selected .plant-batch-select { border-color: var(--app-accent); background: var(--app-accent); color: var(--theme-accent-text, white); }
.card-location :deep(.location-trail-link) { position: relative; z-index: 2; }
</style>
