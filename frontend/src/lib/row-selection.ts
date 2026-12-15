import { computed, ref } from 'vue';

export function useRowSelection() {
  const selected = ref<string[]>([]);
  const selectedIds = computed(() => new Set(selected.value));

  function selectMany(ids: string[], checked: boolean) {
    const next = new Set(selectedIds.value);
    for (const id of ids) {
      if (checked) next.add(id);
      else next.delete(id);
    }
    selected.value = [...next];
  }

  function select(id: string, checked: boolean) {
    selectMany([id], checked);
  }

  return { selected, selectedIds, select, selectMany };
}
