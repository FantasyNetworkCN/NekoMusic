<template>
  <div class="subpage">
    <header class="subpage__head">
      <div>
        <h1 class="subpage__title">插件管理</h1>
        <p class="subpage__desc">
          热加载、热卸载、热重载受信任的 Java 插件。插件运行在后端同一 JVM 内，可直接调用全部服务，
          并通过字节码 Hook 修改任意后端方法。
        </p>
      </div>
      <div class="subpage__actions">
        <NButton variant="secondary" icon="refresh" :disabled="loading" @click="loadPlugins">
          重新加载
        </NButton>
      </div>
    </header>

    <p v-if="loadError" class="err">
      <NIcon name="triangle-alert" :size="16" />
      {{ loadError }}
    </p>

    <NCard pad="lg" class="panel">
      <div class="status-grid">
        <div>
          <p class="status-grid__label">字节码引擎</p>
          <NTag :variant="manager.instrumentationAvailable ? 'success' : 'danger'" size="sm">
            {{ manager.instrumentationAvailable ? '已启用' : '未启用' }}
          </NTag>
        </div>
        <div>
          <p class="status-grid__label">插件目录</p>
          <code class="path">{{ manager.directory || '../plugins' }}</code>
        </div>
        <div>
          <p class="status-grid__label">安装 / 启用</p>
          <strong>{{ manager.installed || 0 }} / {{ manager.enabled || 0 }}</strong>
        </div>
      </div>
      <p v-if="!manager.instrumentationAvailable" class="notice">
        <NIcon name="triangle-alert" :size="16" />
        后端未通过 <code>-javaagent</code> 启动。生命周期、路由和事件仍可用，但插件方法 Hook 会失败。
      </p>
    </NCard>

    <NCard pad="lg" class="panel">
      <div class="upload">
        <div class="upload__copy">
          <h2 class="panel__title">上传插件</h2>
          <p class="hint">
            仅接受带 <code>neko-plugin.json</code> 的 JAR；上传后直接写入运行目录的
            <code>plugins/</code>。插件拥有完整 Java 权限，请只安装可信来源。
          </p>
        </div>
        <div class="upload__actions">
          <input ref="fileInput" type="file" accept=".jar,application/java-archive" hidden @change="onFilePick" />
          <NButton variant="secondary" icon="upload" :disabled="uploading" @click="fileInput?.click()">
            {{ selectedFile ? selectedFile.name : '选择 JAR' }}
          </NButton>
          <NButton
            variant="primary"
            icon="zap"
            :disabled="!selectedFile || uploading"
            :loading="uploading"
            @click="uploadPlugin"
          >
            上传并热载
          </NButton>
        </div>
      </div>
    </NCard>

    <NCard pad="lg" class="panel">
      <div class="panel__head">
        <h2 class="panel__title">已安装插件</h2>
        <span class="hint">{{ plugins.length }} 个</span>
      </div>

      <div v-if="loading" class="loading">
        <NSkeleton v-for="i in 3" :key="i" width="100%" height="66" radius="12" />
      </div>

      <div v-else-if="!plugins.length" class="empty">
        还没有安装插件。上传 JAR 后会出现在这里。
      </div>

      <div v-else class="plugin-list">
        <article v-for="plugin in plugins" :key="plugin.id" class="plugin">
          <div class="plugin__main">
            <div class="plugin__title-row">
              <strong class="plugin__name">{{ plugin.name || plugin.id }}</strong>
              <code class="plugin__id">{{ plugin.id }}</code>
              <NTag :variant="statusVariant(plugin.status)" size="sm">{{ statusLabel(plugin.status) }}</NTag>
            </div>
            <p v-if="plugin.description" class="plugin__desc">{{ plugin.description }}</p>
            <p class="plugin__meta">
              <span>v{{ plugin.version }}</span>
              <span v-if="plugin.author">{{ plugin.author }}</span>
              <span>{{ plugin.fileName }}</span>
              <span>{{ formatSize(plugin.size) }}</span>
              <span>Hook {{ plugin.hooks }} · 路由 {{ plugin.routes }}</span>
            </p>
            <p v-if="plugin.lastError" class="plugin__error" :title="plugin.lastError">
              {{ plugin.lastError }}
            </p>
          </div>

          <div class="plugin__actions">
            <NButton
              v-if="plugin.enabled"
              size="sm"
              variant="secondary"
              icon="rotate-cw"
              :loading="busyId === plugin.id"
              @click="runAction(plugin, 'reload')"
            >
              热重载
            </NButton>
            <NButton
              v-if="plugin.enabled"
              size="sm"
              variant="danger"
              icon="power"
              :disabled="busyId === plugin.id"
              @click="runAction(plugin, 'disable')"
            >
              热卸载
            </NButton>
            <NButton
              v-else
              size="sm"
              variant="primary"
              icon="power"
              :loading="busyId === plugin.id"
              @click="runAction(plugin, 'enable')"
            >
              热加载
            </NButton>
            <NButton
              size="sm"
              variant="ghost"
              icon="trash-2"
              :disabled="plugin.enabled || busyId === plugin.id"
              title="移除插件文件"
              @click="askDelete(plugin)"
            />
          </div>
        </article>
      </div>
    </NCard>

    <NModal v-model="deleteOpen" title="移除插件" size="sm">
      <p>确定移除 <strong>{{ deleteTarget?.name || deleteTarget?.id }}</strong>？</p>
      <p class="hint">插件文件会从运行目录的 <code>plugins/</code> 中删除，插件数据目录保留。</p>
      <template #footer>
        <NButton variant="secondary" :disabled="deleting" @click="deleteOpen = false">取消</NButton>
        <NButton variant="danger" icon="trash-2" :loading="deleting" @click="confirmDelete">确认移除</NButton>
      </template>
    </NModal>
  </div>
</template>

<script setup>
import { onMounted, reactive, ref } from 'vue'
import { useToast } from '@/composables/useToast'
import NIcon from '@/icons/NIcon.vue'
import { NButton, NCard, NModal, NSkeleton, NTag } from '@/ui'
import {
  actionAdminPlugin,
  deleteAdminPlugin,
  fetchAdminPlugins,
  uploadAdminPlugin
} from '@/api/adminPlugins.js'

const toast = useToast()
const manager = reactive({})
const plugins = ref([])
const loading = ref(false)
const loadError = ref('')
const selectedFile = ref(null)
const fileInput = ref(null)
const uploading = ref(false)
const busyId = ref('')
const deleteOpen = ref(false)
const deleteTarget = ref(null)
const deleting = ref(false)

const statusLabel = (status) => ({
  ENABLED: '已启用',
  DISABLED: '已停用',
  FAILED: '加载失败'
}[status] || status)

const statusVariant = (status) => ({
  ENABLED: 'success',
  DISABLED: 'warning',
  FAILED: 'danger'
}[status] || 'warning')

const formatSize = (bytes) => {
  if (!Number.isFinite(bytes) || bytes < 0) return '—'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MiB`
}

const applyData = (data) => {
  Object.assign(manager, data.manager || {})
  plugins.value = data.plugins || []
}

const loadPlugins = async () => {
  loading.value = true
  loadError.value = ''
  try {
    applyData(await fetchAdminPlugins())
  } catch (e) {
    loadError.value = e.message || '加载插件列表失败'
    toast.error(loadError.value)
  } finally {
    loading.value = false
  }
}

const onFilePick = (event) => {
  const file = event.target.files?.[0] || null
  event.target.value = ''
  selectedFile.value = file
}

const uploadPlugin = async () => {
  if (!selectedFile.value) return
  uploading.value = true
  try {
    await uploadAdminPlugin(selectedFile.value, true)
    selectedFile.value = null
    toast.success('插件已上传并热加载')
    await loadPlugins()
  } catch (e) {
    toast.error(e.message || '上传插件失败')
  } finally {
    uploading.value = false
  }
}

const runAction = async (plugin, action) => {
  busyId.value = plugin.id
  try {
    await actionAdminPlugin(plugin.id, action)
    toast.success(action === 'enable' ? '插件已热加载'
      : action === 'disable' ? '插件已热卸载' : '插件已热重载')
    await loadPlugins()
  } catch (e) {
    toast.error(e.message || '插件操作失败')
  } finally {
    busyId.value = ''
  }
}

const askDelete = (plugin) => {
  deleteTarget.value = plugin
  deleteOpen.value = true
}

const confirmDelete = async () => {
  if (!deleteTarget.value) return
  deleting.value = true
  try {
    await deleteAdminPlugin(deleteTarget.value.id)
    deleteOpen.value = false
    toast.success('插件已移除')
    await loadPlugins()
  } catch (e) {
    toast.error(e.message || '移除插件失败')
  } finally {
    deleting.value = false
  }
}

onMounted(loadPlugins)
</script>

<style scoped>
.subpage { width: 100%; }
.subpage__head {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  justify-content: space-between;
  gap: var(--n-space-4);
  margin-bottom: var(--n-space-5);
}
.subpage__title { font-size: var(--n-text-2xl); margin: 0; }
.subpage__desc {
  max-width: 850px;
  margin: var(--n-space-2) 0 0;
  color: var(--n-text-muted);
  line-height: 1.7;
}
.subpage__actions { display: flex; gap: var(--n-space-2); }
.panel { margin-bottom: var(--n-space-4); }
.panel__head, .upload {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--n-space-4);
}
.panel__title { margin: 0; font-size: var(--n-text-lg); }
.status-grid {
  display: grid;
  grid-template-columns: minmax(140px, 0.8fr) minmax(240px, 2fr) minmax(100px, 0.6fr);
  gap: var(--n-space-5);
  align-items: center;
}
.status-grid__label {
  margin: 0 0 var(--n-space-2);
  color: var(--n-text-muted);
  font-size: var(--n-text-sm);
}
.path {
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.notice, .err {
  display: flex;
  align-items: flex-start;
  gap: var(--n-space-2);
  margin: var(--n-space-4) 0 0;
  padding: var(--n-space-3) var(--n-space-4);
  border: 1px solid var(--n-line);
  border-radius: var(--n-radius-sm);
  background: var(--n-surface-soft);
  color: var(--n-text-muted);
}
.err { color: var(--n-danger); }
.upload__copy { flex: 1 1 520px; }
.upload__actions { display: flex; flex-wrap: wrap; gap: var(--n-space-2); }
.hint { margin: var(--n-space-2) 0 0; color: var(--n-text-muted); font-size: var(--n-text-sm); line-height: 1.6; }
.loading, .plugin-list { display: grid; gap: var(--n-space-3); margin-top: var(--n-space-4); }
.empty {
  padding: var(--n-space-8);
  text-align: center;
  color: var(--n-text-muted);
}
.plugin {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--n-space-4);
  padding: var(--n-space-4);
  border: 1px solid var(--n-line-subtle);
  border-radius: var(--n-radius-md);
  background: var(--n-surface-soft);
}
.plugin__main { flex: 1 1 520px; min-width: 0; }
.plugin__title-row { display: flex; flex-wrap: wrap; align-items: center; gap: var(--n-space-2); }
.plugin__name { font-size: var(--n-text-base); }
.plugin__id { opacity: 0.72; }
.plugin__desc { margin: var(--n-space-2) 0 0; color: var(--n-text-muted); line-height: 1.6; }
.plugin__meta {
  display: flex;
  flex-wrap: wrap;
  gap: var(--n-space-3);
  margin: var(--n-space-2) 0 0;
  color: var(--n-text-faint);
  font-size: var(--n-text-xs);
}
.plugin__error {
  margin: var(--n-space-2) 0 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--n-danger);
  font-size: var(--n-text-xs);
}
.plugin__actions { display: flex; flex-wrap: wrap; gap: var(--n-space-2); }
@media (max-width: 760px) {
  .status-grid { grid-template-columns: 1fr; gap: var(--n-space-3); }
}
</style>
