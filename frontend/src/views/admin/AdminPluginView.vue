<script setup>
import { computed, ref } from 'vue'
import { useRoute } from 'vue-router'
import API_CONFIG from '@/config/apiConfig.js'
import NIcon from '@/icons/NIcon.vue'
import { NButton } from '@/ui'

const route = useRoute()
const reloadKey = ref(0)
const pluginId = computed(() => String(route.params.pluginId || ''))
const userToken = computed(() => localStorage.getItem('userToken') || '')
const pageUrl = computed(() => {
  const id = encodeURIComponent(pluginId.value)
  const token = encodeURIComponent(userToken.value)
  return `${API_CONFIG.BASE_URL}/api/admin/plugins/${id}/ui/?token=${token}&_=${reloadKey.value}`
})

const reload = () => {
  reloadKey.value += 1
}
</script>

<template>
  <div class="subpage">
    <header class="subpage__head">
      <div>
        <h1 class="subpage__title">插件设置</h1>
        <p class="subpage__desc">插件提供独立设置页面，页面接口仍由宿主管理员鉴权保护。</p>
      </div>
      <NButton variant="secondary" icon="refresh" @click="reload">重新加载页面</NButton>
    </header>

    <p v-if="!pluginId || !userToken" class="notice">
      <NIcon name="triangle-alert" :size="16" />
      插件页面参数或管理员会话无效。
    </p>
    <iframe
      v-else
      :key="reloadKey"
      :src="pageUrl"
      class="plugin-frame"
      referrerpolicy="no-referrer"
      sandbox="allow-forms allow-scripts allow-same-origin allow-downloads"
      title="插件设置页面"
    />
  </div>
</template>

<style scoped>
.subpage {
  display: flex;
  flex-direction: column;
  min-height: 100%;
}
.subpage__head {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  justify-content: space-between;
  gap: var(--n-space-4);
  margin-bottom: var(--n-space-4);
}
.subpage__title { margin: 0; font-size: var(--n-text-2xl); }
.subpage__desc {
  margin: var(--n-space-2) 0 0;
  color: var(--n-text-muted);
}
.plugin-frame {
  flex: 1;
  width: 100%;
  min-height: 720px;
  border: 1px solid var(--n-line);
  border-radius: var(--n-radius-lg);
  background: var(--n-surface);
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
</style>
