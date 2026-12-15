<script setup lang="ts">
import { NAlert } from 'naive-ui';
import { ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { ApiError, apiRequest } from '../api/auth';
import ConfirmRecordDeletion from './ConfirmRecordDeletion.vue';

const props = defineProps<{ kind: 'assets' | 'sensors'; target: { id: string; name: string } }>();
const emit = defineEmits<{ cancel: []; deleted: [id: string]; accessLost: [cause: ApiError] }>();
const { t, te } = useI18n();
const busy = ref(false);
const error = ref('');

async function remove() {
 if (busy.value) return;
 busy.value = true;
 error.value = '';
 const id = props.target.id;
 try {
  await apiRequest<void>(props.kind + '/' + encodeURIComponent(id), { confirm_id: id }, { method: 'DELETE' });
  emit('deleted', id);
 } catch (cause) {
  if (cause instanceof ApiError && cause.status === 401) {
   emit('cancel');
   emit('accessLost', cause);
  } else {
   error.value = cause instanceof ApiError && cause.status === 403 ? 'assets.errors.permission'
    : cause instanceof ApiError && te(cause.code) ? cause.code : 'auth.errors.requestFailed';
  }
 } finally {
  busy.value = false;
 }
}
</script>

<template>
 <ConfirmRecordDeletion :name="target.name" :busy="busy"
  :message="t(kind === 'assets' ? 'assets.confirmDeletion' : 'assets.confirmChannelDeletion', { name: target.name })"
  @cancel="emit('cancel')" @confirm="remove">
  <NAlert v-if="error" type="error" role="alert">{{ t(error) }}</NAlert>
 </ConfirmRecordDeletion>
</template>
