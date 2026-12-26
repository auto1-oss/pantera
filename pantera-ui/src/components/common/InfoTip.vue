<script setup lang="ts">
/** An info icon that shows its help text on hover; screen readers read the same text. */
defineProps<{ text: string }>()
</script>

<template>
  <i
    v-tooltip.top="{ value: text, class: 'info-tip' }"
    class="pi pi-info-circle text-sm font-normal text-gray-400 hover:text-gray-600 dark:hover:text-gray-300 cursor-help"
    tabindex="0"
    role="img"
    :aria-label="text"
    data-testid="info-tip"
  />
</template>
