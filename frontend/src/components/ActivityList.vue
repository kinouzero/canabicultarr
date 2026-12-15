<script setup lang="ts" generic="T extends { id: string | number }">
import { useI18n } from 'vue-i18n';
import type { useActivityPage } from '../lib/activity-page';
import CollectionPagination from './CollectionPagination.vue';
import AppIcon from './AppIcon.vue';
defineProps<{ feed: ReturnType<typeof useActivityPage<T>>; empty?: string }>();
const { t } = useI18n();
</script>
<template>
 <div class="activity-list" :aria-busy="feed.loading.value">
  <p v-if="feed.failed.value" role="alert">{{ t('followUp.error') }}
   <button type="button" class="link-button" @click="feed.load()">{{ t('followUp.retry') }}</button>
  </p>
  <template v-else-if="feed.result.value">
   <ul v-if="feed.result.value.data.length">
    <li v-for="row in feed.result.value.data" :key="row.id"><slot :row="row" /></li>
   </ul>
   <p v-else class="activity-empty"><AppIcon name="journal" />{{ empty || t('followUp.none') }}</p>
   <CollectionPagination v-if="feed.result.value.last_page > 1" :page="feed.result.value.current_page" :last-page="feed.result.value.last_page"
    :total="feed.result.value.total" :disabled="feed.loading.value" @page="feed.load" />
  </template>
  <p v-else-if="feed.loading.value" role="status">{{ t('followUp.busy') }}</p>
 </div>
</template>
<style scoped>
.activity-list, ul { display: grid; gap: var(--space-2); list-style: none; padding: 0; margin: 0; min-width: 0; }
li, .activity-empty { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2); margin: 0; padding: var(--space-3); background: var(--theme-subtle); border-radius: .7rem; overflow-wrap: anywhere; }
li :deep(.activity-main) { display: grid; flex: 1 1 10rem; min-width: 0; gap: var(--space-1); }
li :deep(small), .activity-empty { color: var(--theme-muted); }
.activity-empty { justify-content: center; }
</style>
