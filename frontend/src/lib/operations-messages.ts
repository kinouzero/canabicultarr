import { useI18n } from 'vue-i18n';
import en from '../locales/en/operations.json';
import fr from '../locales/fr/operations.json';
import { registerModuleMessages } from './locale-messages';

export function useOperationsMessages(): void {
 const { mergeLocaleMessage } = useI18n({ useScope: 'global' });
 registerModuleMessages(mergeLocaleMessage, { en: { operations: en }, fr: { operations: fr } });
}
