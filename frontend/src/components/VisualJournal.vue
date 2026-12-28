<script setup lang="ts">
import PlantLabel from './PlantLabel.vue';
import { computed, ref, useId } from 'vue';
import { useI18n } from 'vue-i18n';
import type { LocationContext } from '../api/types';
import { formatDateTime, instanceDateInput, instanceDisplaySettings } from '../lib/date-time';
import { useActivityPage } from '../lib/activity-page';
import ActivityList from './ActivityList.vue';
import DetailDialog from './DetailDialog.vue';
import ListActionButton from './ListActionButton.vue';
import LocationTreeSelect from './LocationTreeSelect.vue';
import AppIcon from './AppIcon.vue';

type Entry = { id: string; at: string; kind: 'plant'|'entry'|'reading'|'photo'; target: string | null; title: string | null; detail: string | null };
const { t, te, locale } = useI18n();
const id = useId();
const open = ref(false);
const day = ref(instanceDateInput(new Date()).slice(0,10));
const location = ref<LocationContext | null>(null);
const destinations = { plant: ['/plants','plant'], entry: ['/journal','event'], reading: ['/measurements','sensor'], photo: ['/files','file'] } as const;
const icons = { plant: 'leaf', entry: 'journal', reading: 'sensor', photo: 'image' };
const path = computed(() => {
 if (!open.value || !day.value) return null;
 const query = new URLSearchParams({ day: day.value, timezone: instanceDisplaySettings.value.timezone });
 if (location.value) {
  query.set('location_kind', location.value.type);
  query.set('location_id', location.value.id);
 }
 return 'journal/visual?' + query;
});
const feed = useActivityPage<Entry>(() => path.value);
function detail(row: Entry) {
 if (row.kind !== 'plant' || !row.detail) return row.detail;
 const key = ['plants.actions.', 'plants.events.'].map(prefix => prefix + row.detail).find(key => te(key));
 return key ? t(key) : t('followUp.plant');
}
</script>
<template>
 <ListActionButton icon="calendar" :label="t('followUp.visual')" @click="open = true" />
 <DetailDialog v-if="open" module icon="calendar" :title="t('followUp.visual')" :close-label="t('actions.close')" @close="open = false">
  <div class="visual-filters">
   <label>{{ t('followUp.day') }}<input v-model="day" type="date" required></label>
   <LocationTreeSelect :id="id" v-model="location" :label="t('followUp.place')" :placeholder="t('followUp.allPlaces')" />
   <ListActionButton v-if="location" icon="close" :label="t('followUp.allPlaces')" @click="location = null" />
  </div>
  <ActivityList :feed="feed" :empty="t('followUp.emptyDay')" v-slot="{ row }">
   <img v-if="row.kind === 'photo'" :src="'/api/v1/documents/' + row.id + '/thumbnail'" alt="" loading="lazy" />
   <AppIcon v-else :name="icons[row.kind]" />
   <div class="activity-main">
    <small>{{ formatDateTime(row.at,locale) }} · {{ t('followUp.' + row.kind) }}</small>
    <RouterLink v-if="row.target" :to="{path: destinations[row.kind][0], query: { [destinations[row.kind][1]]: row.target }}" @click="open = false"><PlantLabel v-if="row.kind === 'plant' && row.title" :plant="{ id: row.target, name: row.title }" /><template v-else>{{ row.title }}</template></RouterLink>
    <span v-if="row.detail">{{ detail(row) }}</span>
   </div>
  </ActivityList>
 </DetailDialog>
</template>
<style scoped>
.visual-filters { display: flex; flex-wrap: wrap; gap: var(--space-2); align-items: end; margin-bottom: var(--space-3); }
.visual-filters > :not(button) { flex: 1 1 12rem; min-width: 0; }
.visual-filters label { display: grid; gap: var(--space-1); }
img { width: 4.5rem; height: 4.5rem; object-fit: cover; border-radius: .55rem; }
</style>
