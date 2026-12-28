<script setup lang="ts">
import { computed } from 'vue';
import { useI18n } from 'vue-i18n';
import AppIcon from './AppIcon.vue';
import CollectionSelectAllButton from './CollectionSelectAllButton.vue';
import ListActionButton from './ListActionButton.vue';

const props = defineProps<{
 count: number;
 total: number;
 selectLabel: string;
 selectionTarget?: HTMLElement | null;
 disabled?: boolean;
 title?: string;
 summary?: string;
 hideClear?: boolean;
}>();
const emit = defineEmits<{ selectAll: [checked: boolean] }>();
const { t } = useI18n();
const pressed = computed(() => props.count === props.total || (props.count > 0 && 'mixed'));
</script>

<template>
 <Teleport v-if="total" :to="selectionTarget ?? 'body'" :disabled="!selectionTarget">
  <CollectionSelectAllButton :label="selectLabel" :pressed="pressed" :disabled="disabled" @toggle="emit('selectAll', pressed !== true)" />
 </Teleport>
 <div v-if="count && total" class="batch-toolbar-container">
  <section class="batch-toolbar" :aria-label="title ?? t('collection.selection')">
   <div class="batch-overview">
    <span class="batch-symbol" aria-hidden="true"><AppIcon name="check" /></span>
    <div class="batch-selection" role="status">
     <strong>{{ summary ?? t('collection.batch.selected', { count }) }}</strong>
     <small>{{ t('collection.batch.scope', total) }}</small>
    </div>
    <ListActionButton v-if="!hideClear" icon="close" :label="t('collection.batch.clear')" :disabled="disabled" @click="emit('selectAll', false)" />
   </div>
   <div class="batch-action-row"><slot /></div>
  </section>
 </div>
</template>

<style>
.batch-toolbar-container { container-type: inline-size; min-width: 0; }
.batch-toolbar {
 --list-action-size: 2.25rem;
 display: flex;
 align-items: center;
 flex-wrap: wrap;
 gap: var(--ui-content-gap);
 color: var(--theme-text);
}
.batch-overview, .batch-action-row, .batch-action-group {
 display: flex;
 align-items: center;
 min-width: 0;
 gap: var(--ui-control-gap);
}
.batch-symbol {
 display: grid;
 place-items: center;
 width: var(--list-action-size);
 height: var(--list-action-size);
 border-radius: .55rem;
 background: color-mix(in srgb, var(--app-accent) 15%, var(--theme-surface));
 color: color-mix(in srgb, var(--app-accent) 70%, var(--theme-text));
 flex-shrink: 0;
}
.batch-symbol svg { width: 1.1rem; height: 1.1rem; }
.batch-selection { display: grid; line-height: 1.3; font-size: .8rem; font-variant-numeric: tabular-nums; }
.batch-selection small { color: var(--theme-muted); font-size: .72rem; }
.batch-action-row { flex: 1 0 auto; max-width: 100%; gap: var(--ui-content-gap); }
.batch-management { margin-inline-start: auto; }
:is(#workspace-content.workspace-pages, .n-card.app-dialog) .batch-action-group > .n-button {
 min-width: 0;
 height: var(--list-action-size);
 min-height: var(--list-action-size);
 padding: var(--space-1) var(--space-2);
 font-size: .75rem;
 gap: var(--ui-icon-gap);
}
.batch-action-group .n-button .n-button__icon { margin: 0; }
.batch-action-group .n-button__content { white-space: normal; text-align: center; }
@container (44rem < width < 57rem) {
 :is(#workspace-content.workspace-pages, .n-card.app-dialog) .batch-care + .batch-management > .n-button {
  width: var(--list-action-size);
  padding-inline: 0;
 }
 .batch-care + .batch-management .n-button__content { display: none; }
}
@container (max-width: 44rem) {
 .batch-toolbar { --list-action-size: var(--app-control-height); display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--ui-control-gap); }
 .batch-overview .list-action-button { margin-inline-start: auto; }
 .batch-action-row { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--ui-control-gap); }
 .batch-action-group {
  margin-inline-start: 0;
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 8.5rem), 1fr));
 }
 .batch-action-row:has(.batch-care) .batch-action-group { grid-template-columns: none; grid-auto-flow: column; grid-auto-columns: minmax(0, 1fr); }
 :is(#workspace-content.workspace-pages, .n-card.app-dialog) .batch-action-group > .n-button {
  padding-inline: var(--space-1);
  gap: var(--space-1);
  font-size: .72rem;
 }
}
@container (max-width: 28rem) {
 .batch-action-row .batch-care + .batch-management:has(> .n-button:nth-child(4)) {
  grid-auto-flow: row;
  grid-template-columns: repeat(2, minmax(0, 1fr));
 }
}
@container (max-width: 22rem) {
 .batch-toolbar { --list-action-size: 2.75rem; }
 :is(#workspace-content.workspace-pages, .n-card.app-dialog) .batch-action-row:has(.batch-care) .n-button {
  flex-direction: column;
  gap: var(--space-0-5);
 }
}
</style>
