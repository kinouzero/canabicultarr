<script setup lang="ts">
import { computed, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton } from 'naive-ui';
import AppIcon from './AppIcon.vue';
import FormDialog from './FormDialog.vue';
import { registerModuleMessages } from '../lib/locale-messages';
import en from '../locales/en/backup-guide.json';
import fr from '../locales/fr/backup-guide.json';

const props = defineProps<{ desktop: boolean }>();
const { t, mergeLocaleMessage } = useI18n({ useScope: 'global' });
registerModuleMessages(mergeLocaleMessage, { en: { backupGuide: en }, fr: { backupGuide: fr } });
const open = ref(false);
const platform = computed(() => props.desktop ? 'desktop' : 'docker');
const documentation = computed(() => 'https://github.com/kinouzero/canabicultarr/wiki/' +
 (props.desktop ? 'desktop#keep-a-backup' : 'deployment#back-up-and-restore'));
</script>

<template>
 <NButton attr-type="button" class="backup-guide-button" @click="open = true">
  <template #icon><AppIcon name="help" /></template>{{ t('backupGuide.open') }}
 </NButton>
 <FormDialog v-if="open" v-model:visible="open" icon="shield" size="compact"
  :title="t(`backupGuide.${platform}.title`)" :close-label="t('actions.close')">
  <div class="backup-guide">
   <p>{{ t('backupGuide.readOnly') }}</p>
   <ol>
    <li v-for="step in ['check', 'isolate', 'verify'] as const" :key="step">
     <strong>{{ t(`backupGuide.${step}`) }}</strong>
     <p>{{ t(`backupGuide.${platform}.${step}`) }}</p>
    </li>
   </ol>
   <a :href="documentation" target="_blank" rel="noopener noreferrer">
    <AppIcon name="externalLink" />{{ t('backupGuide.documentation') }}
   </a>
  </div>
  <template #footer>
   <NButton attr-type="button" type="primary" @click="open = false">
    <template #icon><AppIcon name="check" /></template>{{ t('actions.close') }}
   </NButton>
  </template>
 </FormDialog>
</template>

<style scoped>
.backup-guide-button { justify-self: start; max-width: 100%; }
.backup-guide, .backup-guide ol { display: grid; gap: var(--ui-content-gap); margin: 0; }
.backup-guide ol { padding-inline-start: 1.4rem; }
.backup-guide li { padding-inline-start: var(--space-1); }
.backup-guide li::marker { color: var(--theme-accent); font-weight: 650; }
.backup-guide p { color: var(--theme-muted); margin: 0; line-height: 1.55; }
.backup-guide li p { margin-top: var(--space-1); }
.backup-guide a { display: inline-flex; align-items: center; gap: var(--ui-icon-gap); color: var(--theme-accent); justify-self: start; }
.backup-guide svg { flex: 0 0 1rem; height: 1rem; }
</style>
