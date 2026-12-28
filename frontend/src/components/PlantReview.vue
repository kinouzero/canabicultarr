<script setup lang="ts">
import PlantLabel from './PlantLabel.vue';
import { phaseKeys } from '../lib/lifecycle';
import { computed, onScopeDispose, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import type { Plant } from '../api/plants';
import { apiRequest } from '../api/auth';
import { formatDateTime } from '../lib/date-time';
import DisclosureSummary from './DisclosureSummary.vue';
import { useRememberDisclosure } from '../lib/disclosure-preferences';
import AppIcon from './AppIcon.vue';

type Node = { id: string; name: string; depth: number; parentId?: string };
type Tree = { parents: Node[]; children: Node[]; missing: boolean; partial: boolean; depth: number };
type Summary = {
 stages: { phase: string; name?: string; at: string }[];
 waterings: number; maintenance: number; events: number; knownVolumes: number;
 liters: string | null; weightGrams: string | null; consumption: { name: string; unit: string; quantity: string }[];
};
const vRememberDisclosure = useRememberDisclosure('PlantReview');
const props = defineProps<{ plant: Plant }>();
const emit = defineEmits<{ open: [node: Node] }>();
const { t, te, locale } = useI18n();
const tree = ref<Tree>();
const summary = ref<Summary>();
const abort = new AbortController();
const loading = ref({ family: false, summary: false });
const failed = ref({ family: false, summary: false });
async function fetchSection(section: 'family' | 'summary') {
 if (loading.value[section] || (section === 'family' ? tree.value : summary.value)) return;
 loading.value[section] = true;
 failed.value[section] = false;
 const path = 'plants/' + props.plant.id;
 try {
  if (section === 'family') tree.value = await apiRequest<Tree>(path + '/lineage', undefined, { signal: abort.signal });
  else summary.value = await apiRequest<Summary>(path + '/archive-summary', undefined, { signal: abort.signal });
 } catch { failed.value[section] = !abort.signal.aborted; }
 finally { loading.value[section] = false; }
}
onScopeDispose(() => abort.abort());
const sections = computed(() => (['family','summary'] as const).filter(key => key === 'family' ? phaseKeys.value.includes('cutting') && (props.plant.isCutting || props.plant.cuttingsCount) : props.plant.phase === 'archived'));
const descendants = computed(() => {
 const children = tree.value?.children ?? [];
 function branch(id: string): Node[] { return children.filter(row => row.parentId === id).flatMap(row => [row, ...branch(row.id)]); }
 return branch(props.plant.id);
});
function amount(quantity: string | null, unit: string) {
 return quantity === null ? t('followUp.unknown') : Number(quantity).toLocaleString(locale.value, { maximumFractionDigits: 3 }) + ' ' + unit;
}
</script>
<template>
 <details v-for="section in sections" :key="section" v-remember-disclosure="plant.id + ':' + section" class="plant-detail-disclosure"
  @toggle="($event.target as HTMLDetailsElement).open && fetchSection(section)">
  <DisclosureSummary :icon="section === 'family' ? 'sprout' : 'archive'">{{ t('followUp.' + section) }}</DisclosureSummary>
  <div class="review">
   <p v-if="failed[section]" role="alert">{{ t('followUp.error') }} <button type="button" @click="fetchSection(section)">{{ t('followUp.retry') }}</button></p>
   <p v-else-if="loading[section]" role="status">{{ t('followUp.busy') }}</p>
   <template v-else-if="section === 'family' && tree">
    <small>{{ t('followUp.depth', { n: tree.depth }) }}</small>
    <template v-for="group in (['parents', 'children'] as const)" :key="group">
     <strong v-if="tree[group].length">{{ t('followUp.' + group) }}</strong>
     <button v-for="node in group === 'parents' ? tree.parents : descendants" :key="node.id" type="button" class="node"
      :style="{ marginInlineStart: (node.depth - 1) * .85 + 'rem' }" @click="emit('open', node)">
      <small>{{ t('followUp.generation', { n: node.depth }) }}</small><span><PlantLabel :plant="node" /></span><AppIcon name="arrow" />
     </button>
     <small v-if="group === 'parents' && tree.missing">{{ t('followUp.missing') }}</small>
    </template>
    <small v-if="tree.partial">{{ t('followUp.partial') }}</small>
   </template>
   <template v-else-if="section === 'summary' && summary">
    <dl class="record-metrics archive-metrics">
     <div v-for="key in (['actions', 'water', 'care', 'volume', 'weight'] as const)" :key="key" class="record-metric">
      <dt>{{ t('followUp.' + key) }}</dt>
      <dd>{{ ({actions: summary.events, water: summary.waterings, care: summary.maintenance, volume: amount(summary.liters,'L'), weight: amount(summary.weightGrams,'g')})[key] }}</dd>
     </div>
    </dl>
    <small v-if="summary.knownVolumes < summary.waterings">{{ t('followUp.known',{known:summary.knownVolumes,total:summary.waterings}) }}</small>
    <strong>{{ t('followUp.stock') }}</strong>
    <span v-if="!summary.consumption.length">{{ t('followUp.noStock') }}</span>
    <div v-for="(item, i) in summary.consumption" :key="i">{{ item.name }} · {{ amount(item.quantity, item.unit) }}</div>
    <strong>{{ t('followUp.stages') }}</strong>
    <div v-for="(stage,i) in summary.stages" :key="i"><time>{{ formatDateTime(stage.at,locale) }}</time> · {{ te('plants.phases.'+stage.phase) ? t('plants.phases.'+stage.phase) : stage.name || stage.phase }}</div>
   </template>
  </div>
 </details>
</template>
<style scoped>
.review { display: grid; gap: var(--space-2); margin-top: var(--space-3); font-size: .86rem; }
.archive-metrics { display: grid; grid-template-columns: repeat(auto-fit,minmax(min(100%,8rem),1fr)); gap: var(--space-2); margin: 0; }
.node { display: flex; align-items: center; text-align: start; gap: var(--space-2); background: var(--theme-subtle); padding: var(--space-2); border: none; border-radius: .6rem; color: inherit; cursor: pointer; }
.node span { flex: 1; overflow-wrap: anywhere; }
.node:hover { color: var(--theme-focus); }
</style>
