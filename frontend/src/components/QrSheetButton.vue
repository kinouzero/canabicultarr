<script setup lang="ts">
import { defineAsyncComponent, shallowRef } from 'vue';
import { NButton } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import { registerModuleMessages } from '../lib/locale-messages';
import type { QrRecord } from '../lib/record-link';
import AppIcon from './AppIcon.vue';
import en from '../locales/en/qr-labels.json';
import fr from '../locales/fr/qr-labels.json';

const props = defineProps<{ kind: 'plant' | 'strain'; rows: { id: string; name: string }[]; disabled?: boolean }>();
const { t, mergeLocaleMessage } = useI18n({ useScope: 'global' });
registerModuleMessages(mergeLocaleMessage, { en: { qr: en }, fr: { qr: fr } });
const QrSheetDialog = defineAsyncComponent(() => import('./QrSheetDialog.vue'));
const records = shallowRef<QrRecord[]>([]);
function open() {
 records.value = props.rows.map(({ id, name }) => ({ id, name, type: props.kind }));
}
</script>

<template>
 <NButton data-action-icon="qrcode" :aria-label="t('qr.sheetTitle')" :title="t('qr.sheetTitle')" :disabled="disabled || !rows.length" @click="open">
  <template #icon><AppIcon name="qrcode" /></template>{{ t('qr.labels') }}
 </NButton>
 <QrSheetDialog v-if="records.length" :records="records" @close="records = []" />
</template>
