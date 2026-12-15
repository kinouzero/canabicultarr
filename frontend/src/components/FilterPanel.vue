<script setup lang="ts">
import { computed, useId } from 'vue';
import { useI18n } from 'vue-i18n';
import { useCompactLayout } from '../lib/compact-layout';
import { useDisclosureState } from '../lib/disclosure-preferences';
import AppIcon from './AppIcon.vue';

const props = defineProps<{
 scope: string;
 active?: number;
 chips?: { label: string; clear: () => void }[];
 disabled?: boolean;
}>();
const { t } = useI18n();
const id = useId();
const compact = useCompactLayout();
const preferences = useDisclosureState('filters');
const expanded = computed(() => !compact.value || preferences.isOpen(props.scope));
const count = computed(() => props.active ?? props.chips?.length ?? 0);
</script>

<template>
 <button v-if="compact" type="button" class="filter-toggle" :aria-expanded="expanded" :aria-controls="id" @click="preferences.set(scope, !expanded)">
  <AppIcon name="filters" />{{ t('collection.filters') }}
  <span v-if="count">{{ count }}</span>
  <AppIcon name="chevron" />
 </button>
 <div v-if="!expanded && chips?.length" class="filter-chips">
  <button v-for="(chip, index) in chips" :key="index" type="button" :disabled="disabled" :aria-label="t('collection.clearFilter', { name: chip.label })" @click="chip.clear()">
   <span>{{ chip.label }}</span><AppIcon name="close" />
  </button>
 </div>
 <div v-show="expanded" :id="id" class="filter-secondary"><slot /></div>
</template>

<style scoped>
.filter-toggle, .filter-chips button {
 display: inline-flex; align-items: center; gap: var(--space-2); max-width: 100%; padding: var(--space-1-5) var(--space-3);
 background: var(--theme-subtle); color: var(--theme-text); border: 1px solid var(--theme-border); border-radius: .65rem;
 font: inherit; font-size: .8125rem; font-weight: 600; line-height: 1.4; min-height: 2.25rem; cursor: pointer;
}
.filter-toggle { justify-self: start; }
.filter-toggle[aria-expanded="false"] svg:last-child { transform: rotate(-90deg); }
.filter-toggle span { display: grid; place-content: center; min-width: 1.25rem; height: 1.25rem; border-radius: 1rem; color: var(--theme-accent-text); background: var(--theme-accent); font-size: .75rem; }
.filter-chips { display: flex; gap: var(--space-1-5); flex-wrap: wrap; grid-column: 1 / -1; order: 1; }
.filter-chips button { min-height: 2rem; border-radius: 2rem; font-weight: 500; font-size: .75rem; }
.filter-chips span { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.filter-toggle svg, .filter-chips svg { flex: 0 0 1rem; height: 1rem; width: 1rem; }
.filter-toggle:is(:focus-visible, :hover), .filter-chips button:is(:hover, :focus-visible) { border-color: var(--theme-focus); }
</style>
