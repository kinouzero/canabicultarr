<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue';
import { NTooltip } from 'naive-ui';

const candidateSelector = 'button, [role="button"]';
const tooltipSelector = '.icon-button-tooltip';
const tooltip = ref<{ label: string; x: number; y: number; placement: 'top' | 'bottom' } | null>(null);
let anchor: HTMLElement | null = null;
let nativeTitle: string | null = null;
let timer: number | undefined;
let events: AbortController | undefined;

function findButton(target: EventTarget | null) {
 const button = target instanceof Element ? target.closest<HTMLElement>(candidateSelector) : null;
 if (!(button instanceof HTMLElement) || button.innerText.trim() || !button.querySelector('svg, img') || button.closest('[inert]')) return null;
 const labelledBy = (button.getAttribute('aria-labelledby') ?? '').split(/\s+/)
  .map(id => document.getElementById(id)?.textContent?.trim()).filter(Boolean).join(' ');
 const accessibleLabel = labelledBy || button.getAttribute('aria-label')?.trim();
 const label = accessibleLabel || button.title.trim();
 return label ? { button, label, hasAccessibleLabel: Boolean(accessibleLabel) } : null;
}

function hide() {
 window.clearTimeout(timer);
 if (anchor && nativeTitle !== null && !anchor.hasAttribute('title')) anchor.title = nativeTitle;
 anchor = null;
 nativeTitle = null;
 tooltip.value = null;
}

function position(button: HTMLElement, label: string) {
 if (!button.isConnected || !button.getClientRects().length) { hide(); return; }
 const bounds = button.getBoundingClientRect();
 // The coordinate anchor has no height. Use the button edge on the chosen side.
 const placeBelow = bounds.top < window.innerHeight - bounds.bottom;
 tooltip.value = {
  label,
  x: bounds.left + bounds.width / 2,
  y: placeBelow ? bounds.bottom : bounds.top,
  placement: placeBelow ? 'bottom' : 'top',
 };
}

function schedule(target: EventTarget | null, delay: number) {
 if (target instanceof Node && anchor?.contains(target)) {
  if (tooltip.value) window.clearTimeout(timer);
  return;
 }
 const trigger = findButton(target);
 hide();
 if (!trigger) return;
 const { button, label, hasAccessibleLabel } = trigger;
 anchor = button;
 if (hasAccessibleLabel) {
  nativeTitle = button.getAttribute('title');
  button.removeAttribute('title');
 }
 if (delay) timer = window.setTimeout(() => position(button, label), delay);
 else position(button, label);
}

function leave(event: MouseEvent | FocusEvent) {
 if (event.target instanceof Node && anchor?.contains(event.target)
  && !(event.relatedTarget instanceof Node && anchor.contains(event.relatedTarget))) hide();
}

onMounted(() => {
 events = new AbortController();
 const options = { signal: events.signal, capture: true };
 document.addEventListener('pointerover', event => {
  if (event.pointerType === 'touch' || !(event.target instanceof Element)) return;
  if (event.target.closest(tooltipSelector)) { window.clearTimeout(timer); return; }
  if (event.target.closest(candidateSelector)) schedule(event.target, 320);
 }, options);
 document.addEventListener('pointerout', event => {
  const target = event.target;
  if (!anchor || !(target instanceof Element)) return;
  const origin = anchor.contains(target) ? anchor : target.closest(tooltipSelector);
  if (!origin || (event.relatedTarget instanceof Node && origin.contains(event.relatedTarget))) return;
  if (tooltip.value) timer = window.setTimeout(hide, 160);
  else hide();
 }, options);
 document.addEventListener('focusin', event => {
  if (event.target instanceof Element && event.target.matches(':focus-visible')) schedule(event.target, 0);
 }, options);
 document.addEventListener('focusout', leave, options);
 document.addEventListener('transitionend', event => {
  if (anchor && tooltip.value && event.target instanceof Element && event.target.contains(anchor)) {
   position(anchor, tooltip.value.label);
  }
 }, options);
 document.addEventListener('pointerdown', hide, options);
 // Focus may reopen a hint between pointerdown and activation, even if the click removes the button.
 document.addEventListener('click', hide, options);
 document.addEventListener('keydown', event => { if (event.key === 'Escape') hide(); }, options);
 window.addEventListener('scroll', hide, options);
 window.addEventListener('resize', hide, options);
});
onUnmounted(() => { events?.abort(); hide(); });
</script>

<template>
 <NTooltip v-if="tooltip" :show="true" trigger="manual" :placement="tooltip.placement" :x="tooltip.x" :y="tooltip.y"
  :z-index="6500" :animated="false" :show-arrow="false" content-class="icon-button-tooltip">
  <span role="tooltip">{{ tooltip.label }}</span>
 </NTooltip>
</template>

<style>
.n-popover__content.icon-button-tooltip {
 max-inline-size: min(18rem, calc(100vw - var(--space-4)));
 overflow-wrap: anywhere;
}
</style>
