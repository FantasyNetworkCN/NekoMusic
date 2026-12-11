<script setup>
import { computed, ref } from 'vue'
import { useRoute } from 'vue-router'
import API_CONFIG from '@/config/apiConfig.js'
import NIcon from '@/icons/NIcon.vue'

const route = useRoute()
const reloadKey = ref(0)
const loading = ref(true)
const pluginId = computed(() => String(route.params.pluginId || ''))
const userToken = computed(() => localStorage.getItem('userToken') || '')
const pageUrl = computed(() => {
  const id = encodeURIComponent(pluginId.value)
  const token = encodeURIComponent(userToken.value)
  return `${API_CONFIG.BASE_URL}/api/admin/plugins/${id}/ui/?token=${token}&_=${reloadKey.value}`
})

const reload = () => {
  loading.value = true
  reloadKey.value += 1
}
</script>

<template>
  <div class="plugin-view">
    <div v-if="!pluginId || !userToken" class="notice">
      <NIcon name="triangle-alert" :size="16" />
      插件页面参数或管理员会话无效。
    </div>
    <template v-else>
      <div v-if="loading" class="plugin-loading">
        <span class="plugin-loading__dot" />
        正在加载插件页面
      </div>
      <button type="button" class="plugin-reload" title="重新加载插件页面" @click="reload">
        <NIcon name="refresh" :size="16" />
      </button>
      <iframe
        :key="reloadKey"
        :src="pageUrl"
        class="plugin-frame"
        referrerpolicy="no-referrer"
        sandbox="allow-forms allow-scripts allow-same-origin allow-downloads"
        title="插件设置页面"
        @load="loading = false"
      />
    </template>
  </div>
</template>

<style scoped>
.plugin-view {
  position: relative;
  display: flex;
  flex-direction: column;
  width: 100%;
  height: 100%;
  min-height: 100%;
}
.plugin-frame {
  flex: 1;
  width: 100%;
  min-height: 0;
  border: 0;
  border-radius: var(--n-radius-lg);
  background: #08111c;
}
.plugin-reload {
  position: absolute;
  z-index: 5;
  top: 12px;
  right: 18px;
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  border: 1px solid rgba(120, 191, 211, .24);
  border-radius: 9px;
  background: rgba(7, 18, 30, .78);
  color: #8fd9e7;
  backdrop-filter: blur(10px);
}
.plugin-reload:hover {
  background: rgba(18, 55, 70, .9);
  color: #fff;
}
.plugin-loading {
  position: absolute;
  z-index: 4;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 10px;
  color: #93a8b4;
  background: #08111c;
}
.plugin-loading__dot {
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: #53d6e8;
  box-shadow: 0 0 0 0 rgba(83, 214, 232, .55);
  animation: plugin-pulse 1.2s infinite;
}
@keyframes plugin-pulse {
  70% { box-shadow: 0 0 0 10px rgba(83, 214, 232, 0); }
  100% { box-shadow: 0 0 0 0 rgba(83, 214, 232, 0); }
}
.notice {
  display: flex;
  align-items: center;
  gap: var(--n-space-2);
  padding: var(--n-space-4);
  border: 1px solid var(--n-line);
  border-radius: var(--n-radius-md);
  color: var(--n-text-muted);
}
@media (max-width: 900px) {
  .plugin-frame { border-radius: 0; }
}
</style>
