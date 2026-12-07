import API_CONFIG from '@/config/apiConfig.js'

/** 后台插件：列表、上传、热加载 / 热卸载 / 热重载、移除。 */

function requireAdminToken() {
  const token = localStorage.getItem('userToken')
  if (!token) {
    throw new Error('请先登录管理员账号')
  }
  return token
}

async function readJson(response) {
  const data = await response.json().catch(() => ({}))
  if (!response.ok || !data.success) {
    throw new Error(data.message || `请求失败 (${response.status})`)
  }
  return data.data
}

export async function fetchAdminPlugins() {
  const token = requireAdminToken()
  const response = await fetch(`${API_CONFIG.BASE_URL}/api/admin/plugins`, {
    headers: { Authorization: `Bearer ${token}` }
  })
  const data = await readJson(response)
  return {
    manager: data?.manager || {},
    plugins: Array.isArray(data?.plugins) ? data.plugins : []
  }
}

export async function uploadAdminPlugin(file, enable = true) {
  const token = requireAdminToken()
  const form = new FormData()
  form.append('file', file)
  const response = await fetch(
    `${API_CONFIG.BASE_URL}/api/admin/plugins/upload?enable=${enable ? 'true' : 'false'}`,
    {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}` },
      body: form
    }
  )
  return readJson(response)
}

export async function actionAdminPlugin(id, action) {
  const token = requireAdminToken()
  const response = await fetch(
    `${API_CONFIG.BASE_URL}/api/admin/plugins/${encodeURIComponent(id)}/${action}`,
    {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}` }
    }
  )
  return readJson(response)
}

export async function deleteAdminPlugin(id) {
  const token = requireAdminToken()
  const response = await fetch(
    `${API_CONFIG.BASE_URL}/api/admin/plugins/${encodeURIComponent(id)}`,
    {
      method: 'DELETE',
      headers: { Authorization: `Bearer ${token}` }
    }
  )
  return readJson(response)
}
