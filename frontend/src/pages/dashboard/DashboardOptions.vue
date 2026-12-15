<script setup lang="ts">
import { vReorder } from '../../lib/reorder';
import { ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton, NSwitch } from 'naive-ui';
import AppIcon from '../../components/AppIcon.vue';
import FormDialog from '../../components/FormDialog.vue';
import ListActionButton from '../../components/ListActionButton.vue';
import { useDashboardLayout } from '../../lib/dashboard-preferences';

const emit = defineEmits<{ reset: [] }>();
const { t } = useI18n();
const open = ref(false);
const icons = { summary: 'chart', filters: 'filters', locations: 'location' };
const { layout, order, visible, move, toggle, reset } = useDashboardLayout();
const lastVisible = (id: string) => visible.value.length === 1 && visible.value[0] === id;
</script>

<template>
 <ListActionButton icon="settings" :label="t('plantHome.display.title')" @click="open = true" />
 <FormDialog v-if="open" v-model:visible="open" size="compact" icon="settings" :title="t('plantHome.display.title')" :close-label="t('actions.close')">
  <p class="display-help">{{ t('plantHome.display.help') }}</p>
  <ol class="display-sections" v-reorder="move">
   <li v-for="(id, index) in order" :key="id">
    <span data-grip><AppIcon :name="icons[id]" />{{ t(`plantHome.display.${id}`) }}</span>
    <ListActionButton icon="chevron" class="move-up" :label="t('assets.moveTileUp', { name: t(`plantHome.display.${id}`) })" :disabled="index === 0" @click="move(index, -1)" />
    <ListActionButton icon="chevron" :label="t('assets.moveTileDown', { name: t(`plantHome.display.${id}`) })" :disabled="index === order.length - 1" @click="move(index, 1)" />
    <NSwitch :aria-label="t(`plantHome.display.${id}`)" :value="visible.includes(id)" :disabled="lastVisible(id)" :aria-disabled="lastVisible(id)" @update:value="toggle(id, $event)" />
   </li>
  </ol>
  <div v-for="key in ['compact', 'channels'] as const" :key="key" class="display-option">
   <span><AppIcon :name="key === 'compact' ? 'image' : 'sensor'" />{{ t(`plantHome.display.${key}`) }}</span>
   <NSwitch v-model:value="layout[key]" :aria-label="t(`plantHome.display.${key}`)" />
  </div>
  <template #footer>
   <div class="display-footer">
    <NButton :aria-label="t('plantHome.display.reset')" @click="reset(); emit('reset')"><template #icon><AppIcon name="refresh" /></template>{{ t('actions.reset') }}</NButton>
    <NButton type="primary" @click="open = false"><template #icon><AppIcon name="check" /></template>{{ t('actions.close') }}</NButton>
   </div>
  </template>
 </FormDialog>
</template>

<style scoped>
.display-help { margin: 0 0 var(--ui-content-gap); color: var(--theme-muted); font-size: .82rem; }
.display-sections { display: grid; gap: var(--space-2); list-style: none; margin: 0; padding: 0; }
.display-sections li, .display-option { display: flex; align-items: center; gap: var(--space-1); padding: var(--space-2); font-size: .82rem; font-weight: 550; }
.display-sections li { background: var(--theme-subtle); border-radius: .65rem; }
.display-sections li > span, .display-option > span { display: flex; flex: 1; align-items: center; gap: var(--ui-icon-gap); min-width: 0; overflow-wrap: anywhere; }
.display-sections li > span svg, .display-option > span svg { flex: 0 0 1rem; height: 1rem; color: var(--theme-accent); }
.display-sections .n-switch { margin-inline-start: var(--space-1); }
.display-option { margin-top: var(--space-2); }
.move-up :deep(svg) { transform: rotate(180deg); }
.display-footer { display: flex; justify-content: space-between; flex-wrap: wrap; gap: var(--ui-control-gap); width: 100%; }
</style>
