import { test } from 'node:test'
import assert from 'node:assert/strict'
import { setImmediate as flush } from 'node:timers/promises'
import { useSearchSuggestions } from '../src/composables/useSearchSuggestions.js'

test('下拉防抖、取消、迟到响应、错误、重试与空态', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const pending = []
  t.mock.method(globalThis, 'fetch', (_, options) => new Promise((resolve, reject) => {
    pending.push({ options, resolve, reject })
  }))
  const { onSearchInput, cancelSuggestions, suggestions, suggestionState } = useSearchSuggestions(() => 'test')
  onSearchInput('周')
  t.mock.timers.tick(200)
  onSearchInput('RYD')
  assert.equal(suggestionState.value, 'loading')
  t.mock.timers.tick(159)
  assert.equal(pending.length, 0)
  t.mock.timers.tick(1)
  assert.equal(pending[0].options.headers.Authorization, 'test')
  assert.deepEqual(JSON.parse(pending[0].options.body), { query: 'RYD', view: 'suggest' })
  onSearchInput('520')
  assert.ok(pending[0].options.signal.aborted)
  t.mock.timers.tick(160)
  pending[1].reject(new Error('offline'))
  await flush()
  assert.equal(suggestionState.value, 'error')
  onSearchInput('520')
  t.mock.timers.tick(160)
  pending[2].resolve(Response.json({ success: true, results: [{ title: '520', id: 1 }, { title: '520', id: 2 }] }))
  await flush()
  pending[0].resolve(Response.json({ success: true, results: [] }))
  await flush()
  assert.equal(suggestionState.value, 'done')
  assert.equal(suggestions.value[0].versionCount, 2)
  onSearchInput('abc')
  t.mock.timers.tick(160)
  pending[3].resolve(Response.json({ success: true, results: [] }))
  await flush()
  assert.equal(suggestionState.value, 'empty')
  onSearchInput('取消')
  cancelSuggestions()
  t.mock.timers.tick(500)
  assert.equal(pending.length, 4)
  assert.equal(suggestionState.value, 'idle')
})

function setupRefresh(t) {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const pending = []
  t.mock.method(globalThis, 'fetch', (_, { signal }) => new Promise((resolve, reject) => {
    pending.push({
      signal, reject,
      reply: results => resolve(Response.json({ success: true, results })),
    })
  }))
  const search = useSearchSuggestions(() => null)
  return { ...search, pending, tick: () => t.mock.timers.tick(300) }
}

test('逐字输入、退格和乱序返回时保留已展示的歌曲与高亮词', async t => {
  const { onSearchInput, suggestions, displayedQuery, suggestionState, pending, tick } = setupRefresh(t)
  onSearchInput('R')
  assert.equal(suggestionState.value, 'loading')
  tick()
  pending[0].reply([{ id: 1, title: 'Rain' }])
  await flush()
  const rows = suggestions.value
  for (const q of ['Ra', 'Rag', 'Rage', 'Rag']) {
    onSearchInput(q)
    tick()
    assert.equal(suggestionState.value, 'loading')
    assert.equal(suggestions.value, rows)
    assert.equal(displayedQuery.value, 'R')
  }
  pending[4].reply([{ id: 2, title: 'Rage Your Dream' }])
  await flush()
  for (const req of pending.slice(1, 4)) {
    assert.ok(req.signal.aborted)
    req.reply([])
  }
  await flush()
  assert.equal(suggestions.value[0].id, 2)
  assert.equal(displayedQuery.value, 'Rag')
  assert.equal(suggestionState.value, 'done')
})

test('组词暂停、失败保留旧行，重试成功为空才清空列表', async t => {
  const { onSearchInput, beginRefresh, pending, tick, suggestions, suggestionState } = setupRefresh(t)
  onSearchInput('周')
  tick()
  pending[0].reply([{ id: 7, title: '周末' }])
  await flush()
  onSearchInput('周一')
  beginRefresh()
  tick()
  assert.equal(pending.length, 1)
  assert.equal(suggestions.value[0].id, 7)
  onSearchInput('周二')
  tick()
  pending[1].reject(new Error('模拟断网'))
  await flush()
  assert.equal(suggestionState.value, 'error')
  assert.equal(suggestions.value[0].id, 7)
  onSearchInput('周二')
  tick()
  pending[2].reply([])
  await flush()
  assert.equal(suggestionState.value, 'empty')
  assert.deepEqual(suggestions.value, [])
})

test('清空和关闭后，迟到的请求不能重新打开下拉框', async t => {
  const { onSearchInput, cancelSuggestions, pending, tick, suggestionState, suggestions, displayedQuery } = setupRefresh(t)
  for (const close of [() => onSearchInput('  '), cancelSuggestions]) {
    onSearchInput('RYD')
    tick()
    close()
    assert.ok(pending.at(-1).signal.aborted)
    pending.at(-1).reply([{ id: 1, title: 'Rage Your Dream' }])
    await flush()
    assert.equal(suggestionState.value, 'idle')
    assert.deepEqual(suggestions.value, [])
    assert.equal(displayedQuery.value, '')
  }
})
