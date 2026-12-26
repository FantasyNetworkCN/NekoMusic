import { computed, ref } from 'vue'
import API_CONFIG from '../config/apiConfig.js'
import { versions, searchDelay } from '../utils/searchDisplay.js'

export function useSearchSuggestions(getToken) {
  const searchResults = ref([])
  const displayedQuery = ref('')
  const suggestionState = ref('idle')
  const suggestions = computed(() => versions(searchResults.value).map(group => ({
    ...group.primary, versionCount: group.rows.length,
  })))
  let debounceTimer = null
  let suggestionController = null

  // 中止网络请求与清空面板分开，输入期间保留上一批结果及其高亮词。
  function stopRequest() {
    clearTimeout(debounceTimer)
    debounceTimer = null
    suggestionController?.abort()
    suggestionController = null
  }

  function cancelSuggestions() {
    stopRequest()
    displayedQuery.value = ''
    searchResults.value = []
    suggestionState.value = 'idle'
  }

  async function fetchSearchResults(query) {
    debounceTimer = null
    const controller = new AbortController()
    suggestionController = controller
    const { signal } = controller
    try {
      const headers = { 'Content-Type': 'application/json' }
      const token = getToken()
      if (token) headers.Authorization = token
      const response = await fetch(`${API_CONFIG.BASE_URL}/api/music/search`, {
        method: 'POST',
        headers,
        body: JSON.stringify({ query: query.trim(), view: 'suggest' }),
        signal,
      })
      const data = await response.json()
      if (signal.aborted) return
      if (response.ok && data.success && Array.isArray(data.results)) {
        suggestionState.value = data.results.length ? 'done' : 'empty'
        displayedQuery.value = query.trim()
        searchResults.value = data.results
      } else suggestionState.value = 'error'
    } catch {
      if (!signal.aborted) suggestionState.value = 'error'
    } finally {
      if (suggestionController === controller) suggestionController = null
    }
  }

  function beginRefresh() {
    stopRequest()
    suggestionState.value = 'loading'
  }

  function onSearchInput(query) {
    if (!query.trim()) return cancelSuggestions()
    beginRefresh()
    debounceTimer = setTimeout(() => fetchSearchResults(query), searchDelay(query))
  }

  return { suggestionState, suggestions, displayedQuery, beginRefresh, cancelSuggestions, onSearchInput }
}
