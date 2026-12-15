<script setup lang="ts">
import AppIcon from './AppIcon.vue';

defineProps<{ name: string; recordId?: string; code?: string | null }>();
</script>

<template>
 <span class="record-card-title-row">
  <span class="record-card-identity">
   <span class="record-card-title record-card-title-text" :title="name">{{ name }}</span>
   <span v-if="code || recordId" class="card-reference" :title="code || recordId">#{{ code || recordId?.slice(0, 8) }}</span>
  </span>
  <AppIcon name="arrow" />
 </span>
</template>

<style scoped>
.record-card-identity { display: flex; align-items: baseline; gap: var(--space-2); min-width: 0; }
.record-card-identity .card-reference {
 flex: 0 0 auto; max-width: 45%; font: 400 .65rem ui-monospace, monospace;
 color: var(--theme-muted); letter-spacing: normal;
}
</style>
