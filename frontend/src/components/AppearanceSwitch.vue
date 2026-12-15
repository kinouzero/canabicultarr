<script setup lang="ts">
import { NSwitch } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import AppIcon from './AppIcon.vue';
import { appearanceIsDark, setAppearance } from '../lib/appearance';

const { t } = useI18n();
const themeOverrides = { buttonColor: 'var(--app-neutral-button-fill)', iconColor: 'var(--theme-text)' };
</script>

<template>
 <NSwitch
  class="appearance-switch"
  size="large"
  :value="appearanceIsDark"
  :theme-overrides="themeOverrides"
  :aria-label="t('appearance.darkMode')"
  :title="t(appearanceIsDark ? 'appearance.useLight' : 'appearance.useDark')"
  @update:value="setAppearance($event ? 'dark' : 'light')"
 >
  <template #icon><AppIcon :name="appearanceIsDark ? 'moon' : 'sun'" /></template>
 </NSwitch>
</template>

<style scoped>
.appearance-switch { align-self: flex-start; flex-shrink: 0; margin: var(--space-1) var(--space-6); }
.appearance-switch svg { width: .9rem; height: .9rem; }
</style>
