<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue';
import { NInput, type InputInst } from 'naive-ui';

defineProps<{ label: string; value: string }>();
const emit = defineEmits<{ 'update:value': [value: string] }>();
const input = ref<InputInst>();
const header = ref<HTMLElement>();
defineExpose({ focus: () => input.value?.focus() });

let dispose: (() => void) | undefined;
onMounted(() => {
 const filter = header.value;
 const menu = filter?.closest<HTMLElement>('.n-base-select-menu, .n-tree-select-menu');
 const viewport = window.visualViewport;
 if (!filter || !menu || !matchMedia('(any-pointer: coarse)').matches) return;

 // Hiding the soft keyboard may blur the input without focusing another element.
 // Keep keyboard navigation in the menu without reopening the soft keyboard.
 function retainMenu(event: FocusEvent) {
  if (event.relatedTarget !== null) return;
  event.stopPropagation();
  queueMicrotask(() => {
   if (document.activeElement === document.body && document.hasFocus()) menu?.focus({ preventScroll: true });
  });
 }
 filter.addEventListener('focusout', retainMenu);

 // Naive UI anchors to the layout viewport. The keyboard can shrink and pan
 // just the visual viewport, leaving the search field behind the keyboard.
 let frame = 0;
 let offsetX = 0;
 let offsetY = 0;
 const fit = () => {
  frame = 0;
  if (!viewport) return;
  const gap = 8;
  const width = Math.max(0, viewport.width - 2 * gap);
  const height = Math.max(0, viewport.height - 2 * gap);
  const footer = menu.querySelector<HTMLElement>('[data-action]');
  const reserved = (filter.parentElement?.offsetHeight ?? filter.offsetHeight) + (footer?.offsetHeight ?? 0);
  menu.style.setProperty('--select-menu-width', `${width}px`);
  menu.style.setProperty('--select-list-height', `${Math.max(0, height - reserved)}px`);
  const rect = menu.getBoundingClientRect();
  const left = viewport.offsetLeft + gap - (rect.left - offsetX);
  const top = viewport.offsetTop + gap - (rect.top - offsetY);
  offsetX = Math.max(left, Math.min(0, left + width - rect.width));
  offsetY = Math.max(top, Math.min(0, top + height - rect.height));
  menu.style.translate = `${offsetX}px ${offsetY}px`;
 };
 const schedule = () => { if (!frame) frame = requestAnimationFrame(fit); };
 const resize = new ResizeObserver(schedule);
 resize.observe(menu);
 viewport?.addEventListener('resize', schedule);
 viewport?.addEventListener('scroll', schedule);
 window.addEventListener('scroll', schedule, true);
 dispose = () => {
  filter.removeEventListener('focusout', retainMenu);
  resize.disconnect();
  cancelAnimationFrame(frame);
  viewport?.removeEventListener('resize', schedule);
  viewport?.removeEventListener('scroll', schedule);
  window.removeEventListener('scroll', schedule, true);
 };
});
onBeforeUnmount(() => dispose?.());
</script>
<template>
 <div ref="header" class="select-filter" @mousedown.stop>
  <NInput ref="input" :value="value" :placeholder="label" :input-props="{ 'aria-label': label }" @update:value="emit('update:value', $event)" />
 </div>
</template>
