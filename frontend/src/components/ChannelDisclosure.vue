<script setup lang="ts">
import ListActionButton from './ListActionButton.vue';

defineProps<{ settingsLabel?: string; disabled?: boolean }>();
const emit = defineEmits<{ configure: [] }>();
</script>

<template>
 <div class="channel-disclosure" :class="{ configurable: settingsLabel }">
  <ListActionButton v-if="settingsLabel" class="channel-settings" icon="settings" :label="settingsLabel"
   :disabled="disabled" aria-haspopup="dialog" @click.stop="emit('configure')" />
  <slot />
 </div>
</template>

<style scoped>
.channel-disclosure { --channel-header-size: 2.25rem; position: relative; min-width: 0; }
.channel-settings { --list-action-size: var(--channel-header-size); position: absolute; inset-block-start: 0; inset-inline-start: 0; }
.configurable > :deep(details > .disclosure-summary) {
 height: var(--channel-header-size); width: auto; margin-inline-start: calc(var(--channel-header-size) + var(--space-2));
 border: 1px solid var(--theme-border); background: var(--theme-surface);
}
</style>
