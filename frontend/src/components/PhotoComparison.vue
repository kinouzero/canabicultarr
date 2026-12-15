<script setup lang="ts">
import { computed, ref, useId } from 'vue';
import { useI18n } from 'vue-i18n';
import type { RecordPhoto } from '../api/photos';
import { photoPreviewUrl } from '../lib/photo-urls';
import AppIcon from './AppIcon.vue';
import DetailDialog from './DetailDialog.vue';

const props = defineProps<{ photos: (RecordPhoto & { timestamp: string })[]; selectedId: string }>();
const emit = defineEmits<{ close: [] }>();
const { t } = useI18n();
const id = useId();
const position = ref(50);
const failed = ref(new Set<string>());
const sides = ['before', 'after'] as const;
// Lazy thumbnails can fail after opening. Keep this comparison independent of the strip.
const photos = props.photos;
const newest = photos[0]!;
const selected = ref({
 before: photos.find(photo => photo.id === props.selectedId && photo !== newest)?.id ?? photos.at(-1)!.id,
 after: newest.id,
});
const pair = computed(() => sides.map(side => photos.find(photo => photo.id === selected.value[side])!));
function choose(side: typeof sides[number], value: string) {
 const other = side === 'before' ? 'after' : 'before';
 if (value === selected.value[other]) selected.value[other] = selected.value[side];
 selected.value[side] = value;
}
</script>

<template>
 <DetailDialog module icon="image" :title="t('photoGallery.title')" :close-label="t('actions.close')" @close="emit('close')">
  <div class="comparison">
   <div class="comparison-selectors">
    <div v-for="side in sides" :key="side" class="field">
     <label :for="`${id}-${side}`">{{ t(`photoGallery.${side}`) }}</label>
     <select :id="`${id}-${side}`" :value="selected[side]" v-app-select="{ filter: t('selectControl.filter'), empty: t('selectControl.empty') }" @change="choose(side, ($event.target as HTMLSelectElement).value)">
      <option v-for="photo in photos" :key="photo.id" :value="photo.id">{{ photo.timestamp }} · {{ photo.name }}</option>
     </select>
    </div>
   </div>
   <div class="comparison-stage" :style="{ '--split': position + '%' }">
    <div v-for="(photo, index) in pair" :key="photo.id" class="comparison-frame" :class="sides[index]">
     <img v-if="!failed.has(photo.id)" :src="photoPreviewUrl(photo.url)" :alt="photo.name" draggable="false" @error="failed.add(photo.id)" />
     <span v-else role="status">{{ t('recordDetails.photoUnavailable') }}</span>
     <small>{{ t(`photoGallery.${sides[index]}`) }}</small>
    </div>
    <div class="divider" aria-hidden="true"><span><AppIcon name="chevron" /><AppIcon name="chevron" /></span></div>
    <input v-model.number="position" type="range" min="0" max="100" step="1" :aria-label="t('photoGallery.divider')" :aria-describedby="`${id}-hint`" :aria-valuetext="t('photoGallery.position', { left: position, right: 100 - position })" />
   </div>
   <p :id="`${id}-hint`">{{ t('photoGallery.help') }}</p>
  </div>
 </DetailDialog>
</template>

<style scoped>
.comparison { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--ui-content-gap); }
.comparison-selectors { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 15rem), 1fr)); gap: var(--ui-grid-gap); }
.comparison-selectors .field { display: grid; grid-template-columns: minmax(0, 1fr); min-width: 0; gap: var(--ui-field-gap); }
.comparison-stage { position: relative; isolation: isolate; overflow: hidden; width: 100%; aspect-ratio: 4 / 3; max-height: 56dvh; border-radius: .8rem; }
.comparison-stage:has(input:focus-visible) { outline: 2px solid var(--theme-focus); outline-offset: 2px; }
.comparison-frame { position: absolute; inset: 0; display: grid; place-items: center; background: var(--theme-subtle); }
.comparison-frame img { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: contain; }
.comparison-frame.before { clip-path: inset(0 calc(100% - var(--split)) 0 0); }
.comparison-frame.after { clip-path: inset(0 0 0 var(--split)); }
.comparison-frame small { position: absolute; top: var(--space-2); padding: var(--space-1) var(--space-2); color: var(--theme-photo-text); background: color-mix(in srgb, var(--theme-photo-overlay) 80%, transparent); border-radius: 2rem; }
.before small { left: var(--space-2); }
.after small { right: var(--space-2); }
.comparison-stage input[type="range"] { position: absolute; inset: 0; width: 100%; height: 100%; opacity: 0; cursor: ew-resize; padding: 0; margin: 0; touch-action: pan-y; }
.divider { position: absolute; inset: 0 auto 0 var(--split); width: 2px; transform: translateX(-50%); background: var(--theme-surface); box-shadow: 0 0 0 1px var(--theme-border); }
.divider span { display: flex; align-items: center; justify-content: center; position: absolute; top: 50%; left: 50%; transform: translate(-50%, -50%); width: 2.5rem; height: 2.5rem; border-radius: 50%; color: var(--theme-text); background: var(--theme-surface); border: 1px solid var(--theme-border); }
.divider svg { width: 1rem; height: 1rem; transform: rotate(90deg); }
.divider svg + svg { transform: rotate(-90deg); }
.comparison p { margin: 0; text-align: center; color: var(--theme-muted); font-size: .8rem; }
</style>
