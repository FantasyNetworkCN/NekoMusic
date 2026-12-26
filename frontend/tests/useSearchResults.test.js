import assert from 'node:assert/strict'
import { test } from 'node:test'
import { setImmediate as flush } from 'node:timers/promises'
import { effectScope, nextTick, ref } from 'vue'
import { useSearchResults } from '../src/composables/useSearchResults.js'

const song = { id: 487, title: 'Rage Your Dream' }
const hit = { success: true, results: [song] }
const miss = { success: true, results: [] }
const noPlaylists = { success: true, results: [] }
const noArtist = miss

function setup(t, initial = 'RYD', token = null) {
  // 特意让模拟请求在 abort 后仍能成功或失败，验证迟到响应无法回写。
  const requests = []
  t.mock.method(globalThis, 'fetch', (url, options) => new Promise((resolve, reject) => {
    requests.push({ url, options, resolve, reject, reply: (data) => resolve(Response.json(data)) })
  }))
  t.mock.method(console, 'error', () => {})
  const query = ref(initial)
  const scope = effectScope()
  t.after(() => scope.stop())
  const state = scope.run(() => useSearchResults(query, () => token))

  function takeRound(q, autoAlbums = true) {
    assert.equal(requests.length, 4)
    const round = {}
    for (const req of requests.splice(0)) {
      assert.equal(req.options.method, 'POST')
      const payload = JSON.parse(req.options.body)
      const view = payload.view || 'playlists'
      assert.equal(req.url, view === 'playlists' ? '/api/playlists/search' : '/api/music/search')
      assert.deepEqual(payload, view === 'playlists' ? { query: q } : { query: q, view })
      round[view === 'tracks' ? 'music' : view] = req
    }
    assert.deepEqual(Object.keys(round).sort(), ['albums', 'artists', 'music', 'playlists'])
    if (autoAlbums) round.albums.reply(miss)
    return round
  }

  return {
    state, scope, requests, takeRound,
    async change(q) {
      query.value = q
      await nextTick()
    },
  }
}

test('A → B → A 后忽略旧空响应、旧命中和旧异常，旧请求不能结束当前加载', async (t) => {
  const { state, change, takeRound } = setup(t)
  const first = takeRound('RYD')
  await change('5:20')
  const second = takeRound('5:20')
  await change('RYD')
  const last = takeRound('RYD')
  for (const req of [...Object.values(first), ...Object.values(second)]) {
    assert.ok(req.options.signal.aborted)
  }
  second.music.reply(miss)
  second.playlists.reject(new Error('旧请求失败'))
  second.artists.reply({ success: true, artist: { name: '旧艺人' } })
  await flush()
  assert.equal(state.searchLoading.value, true)
  assert.equal(state.status.playlists, 'loading')
  assert.equal(state.hasAnyResults.value, false)
  assert.equal(state.searchFailed.value, false)

  last.music.reply(hit)
  last.playlists.reply(noPlaylists)
  last.artists.reply(noArtist)
  await flush()
  first.music.reply(miss)
  first.playlists.reply({ success: true, results: [{ name: '旧歌单' }] })
  first.artists.reject(new Error('旧请求失败'))
  await flush()
  assert.deepEqual(state.musicResults.value, [song])
  assert.deepEqual(state.playlistResults.value, [])
  assert.equal(state.pages.artist.rows.length, 0)
  assert.equal(state.searchFailed.value, false)
  assert.equal(state.searchLoading.value, false)
  assert.deepEqual({ ...state.status }, { tracks: 'done', playlists: 'done', artist: 'done', albums: 'done' })
})

test('清空与卸载均使在途请求失效', async (t) => {
  const { state, scope, change, requests, takeRound } = setup(t)
  const old = takeRound('RYD')
  await change('')
  assert.equal(requests.length, 0)
  assert.equal(state.searchLoading.value, false)
  assert.ok(old.music.options.signal.aborted)
  old.music.reply(hit)
  await flush()
  assert.equal(state.hasAnyResults.value, false)

  await change('新歌')
  const current = takeRound('新歌')
  scope.stop()
  assert.ok(current.artists.options.signal.aborted)
  current.music.reply(hit)
  current.artists.reject(new Error('已离开页面'))
  await flush()
  assert.equal(state.hasAnyResults.value, false)
  assert.equal(state.searchFailed.value, false)
})

for (const api of ['playlists', 'artists']) {
  for (const [reason, fail] of [
    ['断网', (req) => req.reject(new Error('断网'))],
    ['HTTP 异常', (req) => req.resolve(new Response(null, { status: 503 }))],
    ['无效 JSON', (req) => req.resolve(new Response('出错了'))],
  ]) {
    test(`${api} ${reason}不阻塞单曲，也不清除已展示的歌曲`, async (t) => {
      const { state, takeRound } = setup(t)
      const round = takeRound('RYD')
      round.music.reply(hit)
      await flush()
      assert.equal(state.searchLoading.value, false)
      assert.deepEqual(state.musicResults.value, [song])
      fail(round[api])
      if (api === 'artists') round.playlists.reply(noPlaylists)
      else round.artists.reply(noArtist)
      await flush()
      assert.equal(state.status[api === 'artists' ? 'artist' : 'playlists'], 'error')
      assert.deepEqual(state.musicResults.value, [song])
      assert.equal(state.tab.value, 'tracks')
      assert.equal(state.searchFailed.value, false)
    })
  }
}

test('歌单和艺人先后失败，仍等待单曲结果', async (t) => {
  const { state, takeRound } = setup(t)
  const round = takeRound('RYD')
  round.playlists.reject(new Error('断网'))
  round.artists.resolve(new Response('', { status: 500 }))
  await flush()
  assert.equal(state.searchLoading.value, true)
  round.music.reply(hit)
  await flush()
  assert.equal(state.searchLoading.value, false)
  assert.deepEqual(state.musicResults.value, [song])
})

test('正常未命中等待全部分类完成，与请求失败区分', async (t) => {
  const { state, takeRound } = setup(t)
  const round = takeRound('RYD')
  round.music.reply(miss)
  round.playlists.reply(noPlaylists)
  await flush()
  assert.equal(state.searchLoading.value, true)
  round.artists.reply(noArtist)
  await flush()
  assert.equal(state.searchLoading.value, false)
  assert.equal(state.hasAnyResults.value, false)
  assert.equal(state.searchFailed.value, false)
})

test('单曲失败时保留歌单，艺人可在曲数为零时单独命中', async (t) => {
  const { state, takeRound, change } = setup(t)
  const round = takeRound('RYD')
  round.music.reject(new Error('断网'))
  round.playlists.reply({ success: true, results: [{ name: '歌单' }] })
  round.artists.reply(noArtist)
  await flush()
  assert.equal(state.tab.value, 'playlists')
  assert.equal(state.status.tracks, 'error')

  await change('艺人')
  const next = takeRound('艺人')
  next.music.reply(miss)
  next.playlists.reply(noPlaylists)
  next.artists.reply({ success: true, results: [{ name: '艺人', musicCount: 0 }] })
  await flush()
  assert.equal(state.hasAnyResults.value, true)
  assert.equal(state.tab.value, 'artist')
})

test('首轮只请求一次，保留原始查询和各接口鉴权约定', (t) => {
  const { takeRound } = setup(t, '5：20', 'test-user')
  const round = takeRound('5：20')
  assert.equal(round.music.options.headers.Authorization, 'test-user')
  assert.equal(round.artists.options.headers.Authorization, 'test-user')
  assert.equal(round.playlists.options.headers.Authorization, undefined)
})

test('歌单先返回也优先展示单曲，后到的艺人结果不会抢走用户选中的标签', async (t) => {
  const { state, takeRound, change } = setup(t)
  const round = takeRound('RYD')
  round.playlists.reply({ success: true, results: [{ name: '歌单' }] })
  await flush()
  round.music.reply(hit)
  await flush()
  assert.equal(state.tab.value, 'tracks')
  state.selectedTab.value = 'playlists'
  round.artists.reply({ success: true, results: [{ name: '歌手' }] })
  await flush()
  assert.equal(state.tab.value, 'playlists')
  await change('Rage Your Dream')
  assert.equal(state.tab.value, 'tracks')
  assert.equal(state.hasAnyResults.value, false)
})

test('没有可展示结果且接口异常时显示失败，不能误报为曲库无结果', async (t) => {
  const { state, takeRound } = setup(t)
  const round = takeRound('RYD')
  round.music.reply(miss)
  round.playlists.reply(noPlaylists)
  round.artists.reply({ success: true, artist: '无效响应' })
  await flush()
  assert.equal(state.searchLoading.value, false)
  assert.equal(state.hasAnyResults.value, false)
  assert.equal(state.searchFailed.value, true)
})

test('专辑单独命中，切换分组后旧请求无法覆盖新作品', async t => {
  const { state, takeRound, requests } = setup(t)
  const round = takeRound('RYD', false)
  const groups = [{ name: 'RYD', artist: '甲' }, { name: 'RYD', artist: '乙' }]
  round.music.reply(miss)
  round.playlists.reply(miss)
  round.artists.reply(miss)
  round.albums.reply({ success: true, results: groups })
  await flush()
  assert.equal(state.tab.value, 'albums')
  state.openGroup(groups[0])
  state.openGroup(groups[1])
  assert.equal(requests[0].options.signal.aborted, true)
  assert.deepEqual(JSON.parse(requests[1].options.body), { query: 'RYD', artist: '乙', view: 'albumTracks' })
  requests[1].reply(hit)
  requests[0].reply(miss)
  await flush()
  assert.deepEqual(state.current.value.rows, [song])
  state.selectTab('albums')
  assert.deepEqual(state.current.value.rows, groups)
})

test('游标零有效，重复点击只发一次，重试与切词保留正确列表', async t => {
  const { state, takeRound, requests, change } = setup(t)
  const round = takeRound('RYD')
  round.music.reply({ ...hit, next: 0 })
  round.artists.reply(miss)
  round.playlists.reply(miss)
  await flush()
  state.loadMore()
  state.loadMore()
  assert.equal(requests.length, 1)
  assert.deepEqual(JSON.parse(requests[0].options.body), { query: 'RYD', view: 'more', skip: [487], cursor: 0 })
  requests[0].reject(new Error('网络错误'))
  await flush()
  assert.equal(state.current.value.failed, true)
  assert.deepEqual(state.musicResults.value, [song])
  state.retry()
  requests[1].reply({ success: true, results: [song, { id: 488 }], next: 488 })
  await flush()
  assert.deepEqual(state.musicResults.value, [song, { id: 488 }])
  state.loadMore()
  await change('新关键词')
  requests[2].reply(hit)
  await flush()
  assert.deepEqual(state.musicResults.value, [])
})
