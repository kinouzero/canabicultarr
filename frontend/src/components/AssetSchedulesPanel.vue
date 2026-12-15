<script setup lang="ts">
import { onMounted, onScopeDispose, ref } from 'vue';
import { NInput, NTag } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import AppIcon from './AppIcon.vue';
import AppMessage from './AppMessage.vue';
import CollectionPagination from './CollectionPagination.vue';
import ListActionButton from './ListActionButton.vue';
import ResetFilters from './ResetFilters.vue';
import ResourceCard from './ResourceCard.vue';
import { ApiError } from '../api/auth';
import { assetsApi, type AssetSchedule, type AssetStatus } from '../api/assets';
import type { Page } from '../api/types';
import { assetCategoryIcon } from '../lib/asset-category';
import { useCollectionPageSize } from '../lib/collection-page-size';
import { queryField, useCollectionQuery } from '../lib/collection-query';
import { formatDateTime } from '../lib/date-time';
import { locationLabel } from '../lib/location';
import { hardwareTabs } from '../tab-paths';

const emit = defineEmits<{ open: [id: string]; accessLost: [cause: ApiError] }>();
const { t, locale } = useI18n();
const pageSize = useCollectionPageSize('hardware-schedules');
const search = ref('');
const status = ref<AssetStatus | ''>('');
const states = ['', 'active', 'maintenance', 'retired'] as const;
const result = ref<Page<AssetSchedule> | null>(null);
const loading = ref(false);
const error = ref(false);
let request = 0;
const command = (isOn: boolean) => t(isOn ? 'assets.power.turnOn' : 'assets.power.turnOff');

async function load(page: number) {
 const current = ++request;
 loading.value = true;
 error.value = false;
 result.value = null;
 try {
  const data = await assetsApi.schedules(search.value, status.value, page, pageSize.value);
  if (current !== request) return;
  if (page > data.meta.last_page) { void collection.go(data.meta.last_page); return; }
  result.value = data;
 } catch (cause) {
  if (current !== request) return;
  error.value = true;
  if (cause instanceof ApiError && [401, 403].includes(cause.status)) emit('accessLost', cause);
 } finally {
  if (current === request) loading.value = false;
 }
}

const collection = useCollectionQuery({
 paths: [hardwareTabs.schedules], prefix: 'schedules.', pageSize,
 fields: { q: queryField.text(search), status: queryField.choice(status, states) },
 load,
});
function reload() { return load(collection.page.value); }
defineExpose({ loading, reload });
onMounted(reload);
onScopeDispose(() => { request++; });
</script>

<template>
 <section class="operations-panel" data-testid="hardware-schedules">
  <AppMessage v-if="error" type="error" closable role="alert">{{ t('auth.errors.requestFailed') }}</AppMessage>
  <div class="search-filters">
   <div class="filter-secondary">
    <div class="filter-field">
     <label for="schedule-search">{{ t('operations.schedules.search') }}</label>
     <NInput v-model:value="search" :input-props="{ id: 'schedule-search' }" maxlength="120" placeholder="" />
    </div>
    <div class="filter-field">
     <label for="schedule-status">{{ t('assets.status') }}</label>
     <select id="schedule-status" v-model="status" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }"><option v-for="state in states" :key="state" :value="state">{{ t(state ? `assets.statuses.${state}` : 'operations.schedules.all') }}</option></select>
    </div>
   </div>
   <ResetFilters @reset="search = ''; status = ''" />
  </div>
  <p v-if="loading" role="status">{{ t('assets.loading') }}</p>
  <template v-else-if="result">
   <div v-if="!result.data.length" class="resource-empty"><AppIcon name="clock" /><p>{{ t('operations.schedules.empty') }}</p></div>
   <ul v-else class="operational-list">
    <ResourceCard v-for="asset in result.data" :key="asset.id" :icon="assetCategoryIcon(asset.category)" :eyebrow="t(`assets.categories.${asset.category}`)">
     <template #title>{{ asset.name }}</template>
     <template #badge><NTag :type="asset.status === 'active' ? 'success' : 'default'">{{ t(`assets.statuses.${asset.status}`) }}</NTag></template>
     <dl class="resource-facts">
      <div><dt>{{ t('operations.schedules.provider') }}</dt><dd>{{ asset.provider === 'home_assistant' ? 'Home Assistant' : 'Homebridge' }}</dd></div>
      <div><dt>{{ t('operations.schedules.hours') }}</dt><dd>{{ t('assets.power.schedule', { on: asset.onAt, off: asset.offAt, zone: asset.timezone }) }}</dd></div>
      <div><dt>{{ t('operations.schedules.next') }}</dt><dd v-if="asset.next">{{ command(asset.next.isOn) }} · {{ formatDateTime(asset.next.at, locale) }}</dd><dd v-else>—</dd></div>
      <div><dt>{{ t('operations.schedules.last') }}</dt><dd v-if="asset.last">{{ command(asset.last.isOn) }} · {{ t(`operations.schedules.results.${asset.last.status}`) }} · {{ formatDateTime(asset.last.confirmedAt ?? asset.last.createdAt, locale) }}</dd><dd v-else>{{ t('operations.schedules.never') }}</dd></div>
      <div><dt>{{ t('operations.location') }}</dt><dd>{{ asset.locations.map(place => locationLabel(place)).join(' · ') || t('insights.unassigned') }}</dd></div>
     </dl>
     <template #actions><ListActionButton icon="eye" :label="t('assets.openNamed', { name: asset.name })" @click="emit('open', asset.id)" /></template>
    </ResourceCard>
   </ul>
   <CollectionPagination v-model:page-size="pageSize" :page="result.meta.current_page" :last-page="result.meta.last_page" :total="result.meta.total" :label="t('operations.schedules.title')" @page="collection.go" />
  </template>
 </section>
</template>
