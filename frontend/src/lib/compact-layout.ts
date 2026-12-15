import { onScopeDispose, ref } from 'vue';

export function useCompactLayout() {
 const media = matchMedia('(max-width: 700px)');
 const compact = ref(media.matches);
 const resize = (event: MediaQueryListEvent) => { compact.value = event.matches; };
 media.addEventListener('change', resize);
 onScopeDispose(() => media.removeEventListener('change', resize));
 return compact;
}
