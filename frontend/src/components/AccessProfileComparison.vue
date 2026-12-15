<script setup lang="ts">
import { computed, ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton as Button } from 'naive-ui';
import { accessProfilesApi, accessProfileName, type AccessProfile } from '../api/accessProfiles';
import type { ApiError } from '../api/auth';
import { delegatedPermissions, permissionLabel } from '../api/permissions';
import type { ReferenceOption } from '../api/sensors';
import AppIcon from './AppIcon.vue';
import AppSwitch from './AppSwitch.vue';
import FormDialog from './FormDialog.vue';
import ReferenceSelect from './ReferenceSelect.vue';

const props = defineProps<{ initial: AccessProfile[] }>();
const emit = defineEmits<{ close: []; accessLost: [cause: ApiError] }>();
const { t } = useI18n();
const profiles = ref(props.initial.slice(0, 2));
const differencesOnly = ref(false);
const permissions = computed(() => delegatedPermissions.map(key => {
 const grants = profiles.value.map(profile => profile.permissions.includes(key));
 return { key, grants, different: grants.some(flag => flag !== grants[0]) };
}).filter(row => !differencesOnly.value || row.different));

async function fetchProfiles(search: string, page: number) {
 const result = await accessProfilesApi.list(search, page, 'all');
 const data = result.data.map(profile => ({
  id: profile.id,
  name: accessProfileName(profile.name, t),
  detail: profile.isArchived ? t('accessProfiles.archived') : '',
  profile,
 }));
 return { data, meta: result.meta };
}
function add(option: (ReferenceOption & { profile?: AccessProfile }) | null) {
 const profile = option?.profile;
 if (profile && profiles.value.length < 3 && !profiles.value.some(row => row.id === profile.id)) profiles.value.push(profile);
}
</script>

<template>
 <FormDialog visible icon="shield" :title="t('accessProfiles.comparison')" :close-label="t('actions.cancel')" @update:visible="emit('close')">
  <div class="comparison">
   <p>{{ t('accessProfiles.comparisonLimit') }}</p>
   <div class="comparison-controls">
    <ReferenceSelect id="comparison-add-profile" :label="t('accessProfiles.addToComparison')" :fetch-page="fetchProfiles" :disabled="profiles.length >= 3"
     :exclude-ids="profiles.map(row => row.id)" @option="add" @access-lost="emit('accessLost', $event)" />
    <AppSwitch v-model="differencesOnly" :disabled="profiles.length < 2">{{ t('accessProfiles.differencesOnly') }}</AppSwitch>
   </div>
   <div class="comparison-selection">
    <Button v-for="(profile, index) in profiles" :key="profile.id" :disabled="profiles.length === 1"
     :aria-label="t('accessProfiles.removeFromComparison', { name: accessProfileName(profile.name, t) })" @click="profiles.splice(index, 1)">
     <span class="comparison-number" aria-hidden="true">{{ index + 1 }}</span>
     {{ accessProfileName(profile.name, t) }} <AppIcon v-if="profiles.length > 1" name="close" />
    </Button>
   </div>
   <template v-if="profiles.length > 1">
    <table v-if="permissions.length" :aria-label="t('accessProfiles.comparison')">
     <thead><tr>
      <th scope="col">{{ t('accessProfiles.permissions') }}</th>
      <th v-for="(profile, index) in profiles" :key="profile.id" scope="col" :aria-label="accessProfileName(profile.name, t)">
       <span class="comparison-number" aria-hidden="true">{{ index + 1 }}</span>
       <span class="comparison-name">{{ accessProfileName(profile.name, t) }}</span>
      </th>
     </tr></thead>
     <tbody>
      <tr v-for="row in permissions" :key="row.key" :class="{ different: row.different }">
       <th scope="row">{{ t(permissionLabel(row.key)) }}</th>
       <td v-for="(granted, index) in row.grants" :key="profiles[index].id">
        <span role="img" :aria-label="t(granted ? 'accessProfiles.granted' : 'accessProfiles.notGranted')">
         <AppIcon v-if="granted" name="check" /><span v-else>—</span>
        </span>
       </td>
      </tr>
     </tbody>
    </table>
    <p v-else role="status">{{ t('accessProfiles.samePermissions') }}</p>
   </template>
  </div>
 </FormDialog>
</template>

<style scoped>
.comparison { display: grid; gap: var(--ui-content-gap); grid-template-columns: minmax(0, 1fr); font-size: .82rem; }
.comparison p { margin: 0; color: var(--theme-muted); }
.comparison-controls, .comparison-selection { display: flex; flex-wrap: wrap; align-items: end; gap: var(--ui-control-gap); }
.comparison .comparison-controls > .field { flex: 1 1 15rem; margin: 0; }
.comparison-selection .n-button { max-width: 100%; white-space: normal; height: auto; min-height: var(--app-control-height); }
.comparison-selection :deep(.n-button__content) { min-width: 0; overflow-wrap: anywhere; gap: var(--ui-icon-gap); }
.comparison-selection svg { flex: none; }
.comparison-number { display: none; }
table { width: 100%; table-layout: fixed; border-collapse: collapse; overflow-wrap: anywhere; }
th, td { padding: var(--space-2); border-bottom: 1px solid var(--theme-border); text-align: center; }
th:first-child { width: 41%; text-align: start; }
tbody th { font-weight: 400; }
.different { background: var(--theme-subtle); }
.different th { font-weight: 600; }
td svg { color: var(--theme-success); font-size: 1.2rem; vertical-align: middle; }
@media (max-width: 600px) {
 .comparison-name { display: none; }
 .comparison-number { display: inline-grid; place-items: center; flex-shrink: 0; width: 1.3rem; height: 1.3rem; border-radius: 50%; background: var(--theme-accent); color: var(--theme-accent-text); font-weight: 600; }
 th:first-child { width: 57%; }
 th, td { padding: var(--space-2) var(--space-1); font-size: .75rem; }
}
</style>
