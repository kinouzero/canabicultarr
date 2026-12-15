<script setup lang="ts" generic="T extends PlantDashboardPage['data'][number]">
import PlantBadges from './PlantBadges.vue';
import { computed } from 'vue';
import { useI18n } from 'vue-i18n';
import type { PlantDashboardPage } from '../api/plants';
import { plantTitle } from '../lib/plant-title';
import type { ApiError } from '../api/auth';
import { registerModuleMessages } from '../lib/locale-messages';
import en from '../locales/en/plants.json';
import fr from '../locales/fr/plants.json';
import { stageDelay } from '../lib/action-delay';
import { phaseLabel } from '../lib/lifecycle';
import PlantStageAction from './PlantStageAction.vue';
import { canConfigureChannels, plantSummaryReadings } from '../lib/plant-readings';
import LocationTrail from './LocationTrail.vue';
import AppIcon from './AppIcon.vue';
import CollectionTable from './CollectionTable.vue';
import RecordCardSelection from './RecordCardSelection.vue';
import CollectionIdentity from './CollectionIdentity.vue';
import PlantPhaseIcon from './PlantPhaseIcon.vue';
import PlantAgeTag from './PlantAgeTag.vue';
import WateringNeeded from './WateringNeeded.vue';
import ListActionButton from './ListActionButton.vue';
import PlantReadings from './PlantReadings.vue';
import PlantRecordActions from './PlantRecordActions.vue';
const props = withDefaults(defineProps<{ rows: T[]; loading?: boolean; selectable?: boolean; selectedIds?: string[]; onConfigureChannels?: (plant: T) => void }>(), { loading: false, selectable: false, selectedIds: () => [] });
const emit = defineEmits<{ open: [plant: T]; water: [plant: T]; maintenance: [plant: T]; edit: [plant: T]; lifecycle: [plant: T]; changed: []; accessLost: [cause: ApiError]; select: [id: string, checked: boolean] }>();
const { t, mergeLocaleMessage } = useI18n();
registerModuleMessages(mergeLocaleMessage, { en: { plants: en }, fr: { plants: fr } });
const summaryReadings = computed(() => new Map(props.rows.map(row => [row.id, plantSummaryReadings(row)])));
const columns = computed(() => [
 ...(props.selectable ? [{ key: 'selection', label: t('collection.selection') }] : []),
 { key: 'name', label: t('collection.name') }, { key: 'location', label: t('assets.location') },
 { key: 'action', label: t('collection.nextAction') }, { key: 'watering', label: t('collection.watering') },
 { key: 'readings', label: t('plants.measurements.title') }, { key: 'actions', label: t('collection.actions') },
]);
</script>
<template>
<CollectionTable class="plant-table" :rows="rows" :columns="columns">
<template #heading-selection><span class="sr-only">{{ t('collection.selection') }}</span></template>
<template #selection="{ row }">
 <RecordCardSelection v-if="row.canManage || row.canDelete" :selection="{
  label: t('plants.batch.select', { name: row.name }), checked: selectedIds.includes(row.id),
  disabled: loading, toggle: checked => emit('select', row.id, checked),
 }" />
</template>
<template #name="{ row }"><div class="collection-table-name"><CollectionIdentity :name="plantTitle(row)" :reference="`#${row.id.slice(0, 8)}`" :photo-url="row.photoUrl" image :label="t('plants.open', { name: row.name })" @open="emit('open', row)" /><div class="collection-table-tags stage-tags" :data-delay="stageDelay(row)?.level"><span class="record-badge stage-tag" :title="phaseLabel(row.phase, t)"><PlantPhaseIcon :phase="row.phase" /><span>{{ phaseLabel(row.phase, t) }}</span></span><PlantAgeTag class="stage-tag" :plant="row" /><PlantBadges :plant="row" /></div></div></template>
<template #location="{ row }"><LocationTrail class="collection-table-location" :location="row.location" /></template>
<template #action="{ row }"><PlantStageAction v-if="row.phase !== 'maturation' && row.nextAction" :plant="row" :action="row.nextAction" compact /><span v-else>—</span></template>
<template #watering="{ row }"><div v-if="row.watering.status !== 'unavailable'" class="table-watering"><WateringNeeded :need="row.watering.need" /><span v-if="row.watering.showFertilizerHint !== false || row.watering.status === 'flush'" class="collection-table-tag"><AppIcon name="water" />{{ t(row.watering.showFertilizerHint === false ? 'plants.watering.flush' : row.watering.nextWithProducts === null ? 'plants.watering.noChoice' : row.watering.nextWithProducts ? 'plants.watering.nextWith' : 'plants.watering.nextWithout') }}</span></div><span v-else>—</span></template>
<template #readings="{ row }">
 <div class="table-channels">
  <ListActionButton v-if="onConfigureChannels && canConfigureChannels(row)" icon="settings"
   :label="t('plants.measurements.configure', { name: row.name })" aria-haspopup="dialog" :disabled="loading"
   @click.stop="onConfigureChannels(row)" />
  <PlantReadings v-if="summaryReadings.get(row.id)?.length" show-empty inline compact :context-key="`table:${row.id}`"
   :readings="summaryReadings.get(row.id)!" :limit="row.summarySensorIds == null ? 2 : 0" @access-lost="emit('accessLost', $event)" />
  <small v-else-if="onConfigureChannels && canConfigureChannels(row)">{{ t('plants.measurements.selectedChannels', 0) }}</small>
  <span v-else>—</span>
 </div>
</template>
<template #actions="{ row }"><PlantRecordActions :plant="row" :loading="loading" @changed="emit('changed')" @access-lost="emit('accessLost', $event)" @water="emit('water', row)" @maintenance="emit('maintenance', row)" @edit="emit('edit', row)" @lifecycle="emit('lifecycle', row)" /></template>
</CollectionTable>
</template>
<style scoped>
.table-channels { display: flex; align-items: flex-start; gap: var(--space-2); }
.table-channels small { align-self: center; color: var(--theme-muted); }
.table-watering { display: grid; gap: var(--space-2); }
</style>
