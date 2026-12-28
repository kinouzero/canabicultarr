import { onScopeDispose } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { apiRequest } from '../api/auth';

export async function selectedRecord<T extends { id: string }>(resource: 'users' | 'permission-roles' | 'integrations/http/sources', id: string): Promise<T> {
 const params = new URLSearchParams({ record_id: id, per_page: '1' });
 if (resource === 'permission-roles') params.set('status', 'all');
 const result = await apiRequest<{ data: T[] }>(resource + '?' + params, undefined, { raw: true });
 const record = result.data[0];
 if (!record || record.id !== id) throw new Error('Record unavailable');
 return record;
}

/** Resolve one initial edit link. Remove it before showing the draft so reloads never reopen it. */
export function useEditorHandoff<T>(key: 'edit' | 'channel' | 'source', load: (id: string) => Promise<T>,
 open: (record: T) => Promise<void>, failure: (error: unknown) => void) {
 const route = useRoute();
 const router = useRouter();
 let active = true;
 onScopeDispose(() => { active = false; });
 return async () => {
  const id = route.query[key];
  if (!active || typeof id !== 'string' || !/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(id)) return;
  const path = route.fullPath;
  try {
   const record = await load(id);
   if (!active || route.fullPath !== path) return;
   const query = { ...route.query };
   delete query[key];
   if (!await router.replace({ path: route.path, query }) && active) await open(record);
  } catch (cause) {
   if (active && route.fullPath === path) failure(cause);
  }
 };
}
