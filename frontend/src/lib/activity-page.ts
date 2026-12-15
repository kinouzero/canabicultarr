import { onScopeDispose, ref, shallowRef, watch } from 'vue';
import { apiRequest } from '../api/auth';

interface Page<T> { data: T[]; current_page: number; last_page: number; total: number }

export function useActivityPage<T>(path: () => string | null) {
 const result = shallowRef<Page<T>>();
 const loading = ref(false);
 const failed = ref(false);
 let active: AbortController | undefined;
 async function load(page = 1) {
  active?.abort();
  const base = path();
  failed.value = false;
  if (!base) { loading.value = false; result.value = undefined; return; }
  const controller = active = new AbortController();
  loading.value = true;
  try {
   const data = await apiRequest<Page<T>>(base + (base.includes('?') ? '&' : '?') + 'page=' + page, undefined, { raw: true, signal: controller.signal });
   if (!controller.signal.aborted) result.value = data;
  } catch {
   if (!controller.signal.aborted) { failed.value = true; result.value = undefined; }
  } finally {
   if (!controller.signal.aborted) loading.value = false;
  }
 }
 watch(path, () => { result.value = undefined; void load(); }, { immediate: true });
 onScopeDispose(() => active?.abort());
 return { result, loading, failed, load };
}
