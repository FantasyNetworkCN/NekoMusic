import { computed, reactive, ref, watch } from 'vue'
import API_CONFIG from '../config/apiConfig.js'

async function search(input, signal, getToken) {
  const playlist = input.view === 'playlists'
  const headers = { 'Content-Type': 'application/json' }
  const token = playlist ? null : getToken()
  if (token) headers.Authorization = token
  const endpoint = playlist ? 'playlists' : 'music'
  const response = await fetch(`${API_CONFIG.BASE_URL}/api/${endpoint}/search`, {
    method: 'POST', headers, signal,
    body: JSON.stringify(playlist ? { query: input.query } : input),
  })
  if (!response.ok) throw new Error(`搜索失败（HTTP ${response.status}）`)
  const data = await response.json()
  if (!data.success || !Array.isArray(data.results)) throw new Error('搜索响应格式异常')
  return data
}

const views = { tracks: 'tracks', playlists: 'playlists', artist: 'artists', albums: 'albums' }
const keys = Object.keys(views)
const empty = () => ({ rows: [], next: null, busy: false, failed: false })

export function useSearchResults(searchQuery, getToken) {
  const pages = reactive(Object.fromEntries(keys.map(k => [k, empty()])))
  const status = reactive(Object.fromEntries(keys.map(k => [k, 'idle'])))
  const selectedTab = ref('')
  const selectedGroup = ref(null)
  const detail = reactive(empty())
  const musicResults = computed(() => pages.tracks.rows)
  const playlistResults = computed(() => pages.playlists.rows)
  const hasAnyResults = computed(() => keys.some(k => pages[k].rows.length))
  const searchLoading = computed(() => status.tracks === 'loading'
    || (!hasAnyResults.value && Object.values(status).includes('loading')))
  const searchFailed = computed(() => !hasAnyResults.value && !searchLoading.value
    && Object.values(status).includes('error'))
  const tab = computed(() => selectedTab.value || keys.find(k => pages[k].rows.length) || 'tracks')
  const current = computed(() => selectedGroup.value ? detail : pages[tab.value])
  let round, selection

  function selectTab(key) {
    selection?.abort()
    selectedGroup.value = null
    selectedTab.value = key
    Object.assign(detail, empty())
  }

  async function load(key, append = false) {
    const group = selectedGroup.value
    const page = group ? detail : pages[key]
    if (page.busy || (append && page.next == null)) return
    const { signal } = group ? selection : round
    const input = { query: searchQuery.value, view: views[key] }
    if (group) {
      input.view = key === 'artist' ? 'artistTracks' : 'albumTracks'
      input.query = group.name
      input.artist = group.artist
    } else if (append && key === 'tracks') {
      input.view = 'more'
      input.skip = page.rows.slice(0, 50).map(row => row.id)
    }
    if (append) input.cursor = page.next
    page.busy = true
    page.failed = false
    if (!group && !append) status[key] = 'loading'
    try {
      const data = await search(input, signal, getToken)
      if (signal.aborted) return
      if (append) {
        const identity = row => row.id ?? JSON.stringify([row.name, row.artist])
        const seen = new Set(page.rows.map(identity))
        page.rows.push(...data.results.filter(row => !seen.has(identity(row))))
      } else page.rows = data.results
      page.next = data.next ?? null
      if (!group) status[key] = 'done'
    } catch (err) {
      if (signal.aborted) return
      page.failed = true
      if (!group && !append) status[key] = 'error'
      console.error('搜索失败', err)
    } finally {
      if (!signal.aborted) page.busy = false
    }
  }

  function openGroup(group) {
    const key = tab.value
    selectTab(key)
    selectedGroup.value = group
    selection = new AbortController()
    load(key)
  }

  const retry = () => load(tab.value, current.value.next != null)
  const loadMore = () => load(tab.value, true)
  const reload = ref(0)
  const retryAll = () => { reload.value++ }

  watch([searchQuery, reload], ([query], _, onCleanup) => {
    selectTab('')
    for (const k of keys) {
      Object.assign(pages[k], empty())
      status[k] = 'idle'
    }
    if (!query || query === 'undefined') return
    round = new AbortController()
    onCleanup(() => {
      round.abort()
      selection?.abort()
    })
    keys.forEach(k => load(k))
  }, { immediate: true })

  return { musicResults, playlistResults, status, tab, selectedTab, pages, current,
    selectedGroup, selectTab, openGroup, retry, retryAll, loadMore,
    hasAnyResults, searchLoading, searchFailed }
}
