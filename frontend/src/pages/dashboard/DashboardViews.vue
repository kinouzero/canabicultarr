<script setup lang="ts">
import { computed, ref, useId } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton, NInput } from 'naive-ui';
import AppIcon from '../../components/AppIcon.vue';
import FormDialog from '../../components/FormDialog.vue';
import ListActionButton from '../../components/ListActionButton.vue';
import { dashboardSorts, type DashboardFilters } from '../../api/plants';
import { useInsightPreferences } from '../../lib/insight-preferences';
import { phaseKeys, phaseLabel } from '../../lib/lifecycle';

type View = { name: string; filters: DashboardFilters };
const props = defineProps<{ site: { id: string; name: string }; filters: DashboardFilters; strains: { id: string; name: string }[]; disabled: boolean }>();
const emit = defineEmits<{ apply: [filters: DashboardFilters] }>();
const { t } = useI18n();
const id = useId();
const open = ref(false);
const draft = ref('');
const removing = ref('');
const settings = useInsightPreferences(`layout:dashboard:${props.site.id}`, { views: [] as string[] });

function decode(value: string): View[] {
 try {
  const [name, status, phase, strainId, dueOnly, sort] = JSON.parse(value);
  const identifier = (id: unknown) => typeof id === 'string' && /^[a-zA-Z0-9_-]{0,64}$/.test(id);
  if (typeof name !== 'string' || !name.trim() || name.length > 40 || !['active', 'planned'].includes(status)
   || !identifier(phase) || !identifier(strainId) || typeof dueOnly !== 'boolean' || !dashboardSorts.includes(sort)) return [];
  return [{ name, filters: { status, phase, strainId, dueOnly, sort } }];
 } catch { return []; }
}
const views = computed(() => settings.views.flatMap(decode));
const name = computed(() => draft.value.trim());
const encoded = computed(() => {
 const { status, phase, strainId, dueOnly, sort } = props.filters;
 return JSON.stringify([name.value, status, phase, strainId, dueOnly, sort]);
});
const error = computed(() => {
 if (settings.views.length >= 100) return t('plantHome.views.full');
 if (views.value.some(view => view.name.toLowerCase() === name.value.toLowerCase())) return t('plantHome.views.duplicate');
 if (new TextEncoder().encode(encoded.value).length > 240) return t('plantHome.views.shorter');
 return '';
});
function describe(filters: DashboardFilters) {
 const strain = props.strains.find(row => row.id === filters.strainId);
 if ((filters.strainId && !strain) || (filters.phase && !phaseKeys.value.includes(filters.phase))) return '';
 const group = filters.status === 'planned' ? t('plantHome.planned') : filters.phase ? phaseLabel(filters.phase, t) : t('plantHome.plants');
 return [group, strain?.name, filters.dueOnly && t('plantHome.due'), t(`plantHome.sorts.${filters.sort}`)].filter(Boolean).join(' · ');
}
function save() {
 if (!name.value || error.value || props.disabled || !describe(props.filters)) return;
 settings.views = [...settings.views, encoded.value];
 draft.value = '';
}
function remove(name: string) {
 settings.views = settings.views.filter(value => decode(value)[0]?.name !== name);
 removing.value = '';
}
</script>

<template>
 <ListActionButton icon="star" :label="t('plantHome.views.title')" :disabled="disabled" @click="draft = ''; removing = ''; open = true" />
 <FormDialog v-if="open" v-model:visible="open" icon="star" size="compact" :title="t('plantHome.views.title')" :close-label="t('actions.close')">
  <div class="saved-views">
   <strong>{{ site.name }}</strong>
   <ul v-if="views.length">
    <li v-for="view in views" :key="view.name">
     <button type="button" class="view-choice" :disabled="disabled || !describe(view.filters)" @click="emit('apply', view.filters); open = false">
      <strong>{{ view.name }}</strong><small>{{ describe(view.filters) || t('plantHome.views.unavailable') }}</small>
     </button>
     <template v-if="removing === view.name">
      <ListActionButton icon="close" :label="t('actions.cancel')" @click="removing = ''" />
      <NButton type="error" size="small" @click="remove(view.name)"><template #icon><AppIcon name="trash" /></template>{{ t('actions.delete') }}</NButton>
     </template>
     <ListActionButton v-else icon="trash" :label="t('plantHome.views.remove', { name: view.name })" @click="removing = view.name" />
    </li>
   </ul>
   <form @submit.prevent="save">
    <label :for="id">{{ t('plantHome.views.save') }}</label>
    <small>{{ describe(filters) || t('plantHome.views.unavailable') }}</small>
    <div class="view-form">
     <NInput v-model:value="draft" :input-props="{ id }" :placeholder="t('plantHome.views.name')" :maxlength="40" clearable />
     <NButton attr-type="submit" type="primary" :disabled="!name || !!error || disabled || !describe(filters)"><template #icon><AppIcon name="plus" /></template>{{ t('actions.add') }}</NButton>
    </div>
    <small v-if="error" role="status">{{ error }}</small>
   </form>
  </div>
 </FormDialog>
</template>

<style scoped>
.saved-views, .saved-views ul, .saved-views form { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-2); padding: 0; margin: 0; overflow-wrap: anywhere; }
.saved-views li, .view-form { display: flex; align-items: center; gap: var(--space-2); }
.saved-views li { padding: var(--space-2); background: var(--theme-subtle); border-radius: .6rem; }
.view-choice { display: grid; min-width: 0; gap: var(--space-1); padding: var(--space-1); flex: 1; background: none; color: inherit; border: 0; text-align: start; font: inherit; overflow-wrap: anywhere; }
.view-choice:is(:hover, :focus-visible) strong { color: var(--theme-accent); text-decoration: underline; }
.saved-views small { font-size: .75rem; color: var(--theme-muted); }
.saved-views form { margin-top: var(--space-2); }
.view-form .n-input { flex: 1; min-width: 0; }
</style>
