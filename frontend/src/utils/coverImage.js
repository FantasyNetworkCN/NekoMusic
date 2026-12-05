/**
 * 封面响应式工具
 * ------------------------------------------------------------
 * 后端 `/api/music/cover/{id}` 支持 `?size=` 返回方形缩略图
 * （白名单 96/160/240/320/480/640）。这里生成 srcset，
 * 让浏览器按显示宽度与 DPR 选择最合适的尺寸，避免小卡片加载大图。
 */
import API_CONFIG from '@/config/apiConfig.js'

const COVER_SIZES = [160, 320, 480]

function isCoverApi(url) {
  return typeof url === 'string' && url.includes('/api/music/cover/')
}

/** 生成 srcset；非封面接口 URL 返回 undefined（直接绑定即可，浏览器会忽略） */
export function coverSrcset(url) {
  if (!isCoverApi(url)) return undefined
  const sep = url.includes('?') ? '&' : '?'
  return COVER_SIZES.map((w) => `${url}${sep}size=${w} ${w}w`).join(', ')
}

/** 生成单张封面 URL（默认 320，用于 src 回退） */
export function coverSrc(url, width = 320) {
  if (!isCoverApi(url)) return url
  const sep = url.includes('?') ? '&' : '?'
  return `${url}${sep}size=${width}`
}

/** 解析 API 返回的封面路径；相对路径补全站点域名。 */
export function resolveCoverPath(path, fallbackId = 0) {
  if (typeof path === 'string' && path.trim()) {
    const value = path.trim()
    if (/^(?:https?:|data:|blob:)/i.test(value)) return value
    return `${API_CONFIG.BASE_URL}${value.startsWith('/') ? value : `/${value}`}`
  }
  return `${API_CONFIG.BASE_URL}/api/music/cover/${fallbackId}`
}

/**
 * 从音乐对象取得带版本号的封面 URL。
 *
 * 后端返回的 coverPath/coverFilePath/coverUrl 已包含封面版本；只有旧响应
 * 或本地缓存缺少这些字段时才回退到未版本化地址，此时源站会每次再校验。
 */
export function musicCoverUrl(music, width = 0) {
  const path = typeof music === 'string'
    ? music
    : music?.coverPath || music?.coverFilePath || music?.coverUrl
  const id = typeof music === 'number' ? music : music?.id
  const url = resolveCoverPath(path, id ?? 0)
  return width > 0 ? coverSrc(url, width) : url
}
