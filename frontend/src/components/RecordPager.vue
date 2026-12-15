<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { NButton } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import AppIcon from './AppIcon.vue';
const props = defineProps<{ rows: readonly { id: string }[]; current: string; busy?: boolean }>();
const emit = defineEmits<{ select: [id: string] }>();
const { t } = useI18n();
const pager = ref<HTMLElement>();
watch(() => props.current, () => {
 pager.value?.closest('.record-dialog')?.querySelector('.n-card-content')?.scrollTo(0, 0);
});
const index = computed(() => props.rows.findIndex(row => row.id === props.current));
function move(offset: number) {
 const next = props.rows[index.value + offset];
 if (next && !props.busy) emit('select', next.id);
}
</script>
<template>
 <div v-if="index >= 0 && rows.length > 1" ref="pager" class="record-pager">
  <NButton v-for="direction in [-1, 1]" :key="direction" text
   :aria-label="t(direction < 0 ? 'previousRecord' : 'nextRecord')" :title="t(direction < 0 ? 'previousRecord' : 'nextRecord')"
   :disabled="busy || !rows[index + direction]" @click="move(direction)">
   <AppIcon name="chevron" />
  </NButton>
 </div>
</template>
<style scoped>
.record-pager { display:flex; gap:var(--space-1); margin-inline-end:var(--space-1); }
.record-pager .n-button { width:2rem; height:2rem; border-radius:50%; }
.record-pager svg { width:1rem; height:1rem; transform:rotate(90deg); }
.record-pager .n-button:last-child svg { transform:rotate(-90deg); }
</style>
