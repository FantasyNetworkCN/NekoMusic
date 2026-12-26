<script setup>
import { computed } from 'vue'
import { highlights } from '@/utils/searchDisplay.js'

const props = defineProps({ text: String, query: String, initials: Boolean })
const parts = computed(() => highlights(props.text, props.query, props.initials))
</script>

<template>
  <span><template v-for="(part, i) in parts" :key="i"><mark v-if="part.hit">{{ part.text }}</mark><template v-else>{{ part.text }}</template></template></span>
</template>

<style scoped>
mark {
  background: transparent;
  color: var(--n-accent-strong);
  text-decoration: underline;
  text-underline-offset: 2px;
}
</style>
