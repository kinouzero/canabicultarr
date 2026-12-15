import { useI18n } from 'vue-i18n';
import { computed, reactive, toRefs } from 'vue';
import { seedTypes, type StrainFilters } from '../api/strains';
import { queryField } from './collection-query';

export function useStrainFilters() {
 const defaults = { triploid: '', f1: '', seedType: '' } as const;
 const traits = reactive<StrainFilters>({ ...defaults });
 const { triploid, f1, seedType } = toRefs(traits);
 const traitFields = {
  triploid: queryField.choice(triploid, ['', '1', '0']),
  f1: queryField.choice(f1, ['', '1', '0']),
  seed_type: queryField.choice(seedType, ['', ...seedTypes]),
 };
 const { t } = useI18n();
 const traitChips = computed(() => {
  const chips = [];
  if (triploid.value) chips.push({ label: t(triploid.value === '1' ? 'strainGenetics.triploidOnly' : 'strainGenetics.nonTriploidOnly'), clear: () => { triploid.value = ''; } });
  if (f1.value) chips.push({ label: t(f1.value === '1' ? 'strainGenetics.f1Only' : 'strainGenetics.nonF1Only'), clear: () => { f1.value = ''; } });
  if (seedType.value) chips.push({ label: t(`strainGenetics.seedTypes.${seedType.value}`), clear: () => { seedType.value = ''; } });
  return chips;
 });
 return { traits, traitFields, traitChips, resetTraits: () => Object.assign(traits, defaults) };
}
