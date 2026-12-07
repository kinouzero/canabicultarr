<script setup lang="ts">
import { RouterLink } from 'vue-router';
import { useI18n } from 'vue-i18n';
import AppIcon from './AppIcon.vue';
import CollectionPagination from './CollectionPagination.vue';
import type { InboxPlantActions } from '../api/notifications';
import { formatDateTime } from '../lib/date-time';
import { actionLabel } from '../lib/lifecycle';
import { registerModuleMessages } from '../lib/locale-messages';
import { locationLabel } from '../lib/location';
import { panelPaths } from '../router';
import en from '../locales/en/plants.json';
import fr from '../locales/fr/plants.json';

defineProps<{ actions: InboxPlantActions; busy: boolean }>();
const emit = defineEmits<{ page: [value: number]; open: [] }>();
const { t, locale, mergeLocaleMessage } = useI18n({ useScope: 'global' });
registerModuleMessages(mergeLocaleMessage, { en: { plants: en }, fr: { plants: fr } });
</script>

<template>
 <section class="inbox-actions">
  <h3>{{ t('notifications.inbox.actionsDue') }}</h3>
  <ul class="inbox-action-list">
   <li v-for="item in actions.items" :key="item.id">
    <RouterLink class="inbox-action-link" :to="{ path: panelPaths.plants, query: { plant: item.id } }" @click="emit('open')">
     <span>
      <strong>{{ item.name }}</strong>
      <small v-if="item.location">{{ locationLabel(item.location) }}</small>
     </span>
     <AppIcon name="chevron" />
    </RouterLink>
    <div v-if="item.wateringDue" class="inbox-action-reason"><AppIcon name="water" />{{ t('plants.watering.needed') }}</div>
    <div v-if="item.lifecycle" class="inbox-action-reason">
     <AppIcon :name="item.lifecycle.action?.icon || 'clock'" />
     <span>{{ item.lifecycle.action ? actionLabel(item.lifecycle.action.id, t, item.lifecycle.action) : t('notifications.inbox.lifecycleDue') }}
      <time :datetime="item.lifecycle.dueAt">{{ formatDateTime(item.lifecycle.dueAt, locale) }}</time>
     </span>
    </div>
   </li>
  </ul>
  <CollectionPagination v-if="actions.lastPage > 1" :page="actions.page" :last-page="actions.lastPage" :total="actions.total" :label="t('notifications.inbox.actionsDue')" :disabled="busy" @page="emit('page', $event)" />
 </section>
</template>

<style scoped>
.inbox-actions { margin-bottom: var(--ui-content-gap); }
.inbox-actions h3 { margin: 0 0 var(--space-2); font-size: .9rem; }
.inbox-action-list { display: grid; gap: var(--space-2); margin: 0; padding: 0; list-style: none; }
.inbox-action-list li { padding: var(--space-3); border: 1px solid var(--theme-border); border-radius: .75rem; }
.inbox-action-link { display: flex; justify-content: space-between; align-items: center; gap: var(--space-2); color: var(--theme-text); text-decoration: none; font-size: .85rem; overflow-wrap: anywhere; }
.inbox-action-link:hover strong { text-decoration: underline; }
.inbox-action-link small, .inbox-action-reason time { display: block; color: var(--theme-muted); font-size: .75rem; }
.inbox-action-reason { display: flex; align-items: baseline; gap: var(--space-2); margin-top: var(--space-2); font-size: .8rem; }
.inbox-action-list svg { inline-size: 1em; block-size: 1em; flex: none; align-self: flex-start; margin-top: var(--space-0-5); }
</style>
