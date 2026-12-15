<script setup lang="ts" generic="T extends { id: string }">
import { useRowSelection } from '../lib/row-selection';
import '../styles/collection-layout.css';
import { computed, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { NTable, NSpin } from 'naive-ui';
import type { ApiError } from '../api/auth';
import RecordBatchAction from './RecordBatchAction.vue';
import CollectionLayout from './CollectionLayout.vue';
import CollectionBatchToolbar from './CollectionBatchToolbar.vue';
import RecordCardSelection, { type CardSelection } from './RecordCardSelection.vue';
import { useCollectionView } from '../lib/collection-view';

defineOptions({ inheritAttrs: false });
const props = defineProps<{
  rows: T[];
  columns: { key: string; label: string }[];
  loading?: boolean;
  canSelect?: (row: T) => boolean;
  remove?: (row: T) => Promise<unknown>;
  locked?: boolean;
  rowName?: (row: T) => string;
  preferenceKey?: string;
  gridClass?: string;
  staticGrid?: boolean;
  selectionTarget?: HTMLElement | null;
}>();
const emit = defineEmits<{ removed: []; accessLost: [cause: ApiError] }>();
defineSlots<{
  [name: string]: ((props: { row: T }) => unknown) | undefined;
} & {
  'batch-actions'?: (props: { rows: T[]; clear: (ids: string[]) => void }) => unknown;
  cards?: (props: { selectionFor: (row: T) => CardSelection | undefined }) => unknown;
}>();
const { t } = useI18n();
const mode = useCollectionView(() => props.preferenceKey ?? '');
const showsCards = computed(() => !!props.preferenceKey && mode.value === 'cards');
const { selected, selectedIds, select } = useRowSelection();
const selectable = computed(() => props.rows.filter(row => props.canSelect?.(row)));
const selectedRows = computed(() => selectable.value.filter(row => selectedIds.value.has(row.id)));
const blocked = computed(() => !!(props.loading || props.locked));
watch(selectable, rows => {
  const visible = new Set(rows.map(row => row.id));
  selected.value = selected.value.filter(id => visible.has(id));
});
function selectAll(checked: boolean) {
  selected.value = checked ? selectable.value.map(row => row.id) : [];
}
function rowSelection(row: T): CardSelection {
  return { label: t('collection.batch.select', { name: props.rowName?.(row) ?? row.id }), checked: selectedIds.value.has(row.id), disabled: blocked.value, toggle: checked => select(row.id, checked) };
}
function selectionFor(row: T) {
  return props.canSelect?.(row) ? rowSelection(row) : undefined;
}
function clear(ids: string[]) {
  selected.value = selected.value.filter(id => !ids.includes(id));
}
function removed(ids: string[]) {
  clear(ids);
  emit('removed');
}
</script>

<template>
  <NSpin class="collection-table-container" :show="!!loading" :inert="$attrs.inert as boolean | undefined" :aria-hidden="$attrs['aria-hidden'] as boolean | undefined">
    <CollectionBatchToolbar :total="selectable.length" :count="selectedRows.length" :selection-target="selectionTarget"
      :select-label="t(showsCards ? 'collection.batch.selectAllCards' : 'collection.batch.selectAll')" :disabled="blocked" @select-all="selectAll">
      <div class="batch-action-group batch-management">
        <slot name="batch-actions" :rows="selectedRows" :clear="clear" />
        <RecordBatchAction v-if="remove" :rows="selectedRows" :action="remove" :name="rowName ?? (row => row.id)" :disabled="blocked" :label="t('recordDetails.delete')" icon="trash" destructive @applied="removed" @access-lost="emit('accessLost', $event)" />
      </div>
    </CollectionBatchToolbar>
    <CollectionLayout v-if="showsCards" :preference-key="preferenceKey!" :grid-class="gridClass" :static-grid="staticGrid">
      <slot name="cards" :selection-for="selectionFor" />
    </CollectionLayout>
    <div v-else :data-view="preferenceKey ? 'rows' : undefined" :aria-busy="!!loading" class="collection-scroll" :class="{ 'collection-table-view': preferenceKey }" role="region" tabindex="0" :aria-label="t('collection.tableScroll')">
      <NTable v-bind="$attrs" class="collection-table" size="small" striped :single-line="false" :aria-label="t('collection.table')">
        <thead><tr>
          <th v-if="canSelect" scope="col" class="collection-column-selection" :aria-label="t('collection.selection')" />
          <th v-for="column in columns" :key="column.key" :class="`collection-column-${column.key}`" scope="col">
            <slot :name="`heading-${column.key}`" :row="rows[0]!">{{ column.label }}</slot>
          </th>
        </tr></thead>
        <tbody>
          <tr v-for="row in rows" :key="row.id" :data-record-id="row.id">
            <td v-if="canSelect" class="collection-column-selection">
              <RecordCardSelection v-if="canSelect(row)" :selection="rowSelection(row)" />
            </td>
            <td v-for="column in columns" :key="column.key" :class="`collection-column-${column.key}`">
              <div v-if="column.key === 'actions'" class="table-row-actions"><slot name="actions" :row="row" /></div>
              <slot v-else :name="column.key" :row="row" />
            </td>
          </tr>
          <tr v-if="!rows.length"><td :colspan="columns.length + Number(!!canSelect)"><slot name="empty" :row="rows[0]!" /></td></tr>
        </tbody>
      </NTable>
    </div>
  </NSpin>
</template>

<style scoped>
.collection-table-container { min-width: 0; max-width: 100%; }
.collection-scroll { max-width: 100%; overflow: auto; }
.collection-table { width: 100%; table-layout: auto; }
</style>
