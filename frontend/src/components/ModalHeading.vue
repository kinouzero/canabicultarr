<script setup lang="ts">
import AppIcon from './AppIcon.vue';
defineProps<{ title: string; reference?: string; icon: string }>();
</script>
<template><div class="dialog-heading"><span class="dialog-heading-symbol"><AppIcon :name="icon" /></span><h3>{{ title }}<span v-if="reference" class="record-reference card-reference" :title="reference">#{{ reference.slice(0, 8) }}</span></h3></div></template>
