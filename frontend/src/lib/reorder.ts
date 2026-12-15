import Sortable from 'sortablejs';
import type { ObjectDirective } from 'vue';

type Move = (from: number, offset: number) => void;

export const vReorder: ObjectDirective<HTMLElement, Move> = {
 mounted(element, binding) {
  Sortable.create(element, {
   handle: '[data-grip]',
   animation: 120,
   onMove: event => !event.related.hasAttribute('data-fixed'),
   onEnd({ oldIndex, newIndex, item }) {
    if (oldIndex == null || newIndex == null || oldIndex === newIndex) return;
    // Restore Vue's DOM order before applying the move to the reactive list.
    element.insertBefore(item, element.children[oldIndex + (newIndex < oldIndex ? 1 : 0)] ?? null);
    binding.value(oldIndex, newIndex - oldIndex);
   },
  });
 },
 beforeUnmount(element) { Sortable.get(element)?.destroy(); },
};
