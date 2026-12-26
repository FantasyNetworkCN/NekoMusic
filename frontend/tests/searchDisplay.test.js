import assert from 'node:assert/strict'
import { test } from 'node:test'
import { highlights, versions, searchDelay } from '../src/utils/searchDisplay.js'

test('原样拼回字符，缩写和连续匹配互不混淆', () => {
  for (const [text, key, expected] of [
    ['Rage Your Dream', 'RYD', 'RYD'], ['Everyday', 'RYD', 'ryd'], ['５：２０', '5:20', '５：２０'],
    ['<img>🌙[a+b]', '[a+b]', '[a+b]'], ['周杰伦', '周', '周'], ['👩‍💻音乐', '音乐', '音乐'],
  ]) {
    const parts = highlights(text, key, true)
    assert.equal(parts.map(x => x.text).join(''), text)
    assert.equal(parts.filter(x => x.hit).map(x => x.text).join(''), expected)
  }
})

test('不同专辑分开，同组优先展示可播版本并保留原始编号', () => {
  const rows = [{ id: 1, title: '５２０', playable: false }, { id: 2, title: '520' },
    { id: 3, title: '520', album: '现场' }]
  const groups = versions(rows)
  assert.equal(groups.length, 2)
  assert.equal(groups[0].primary.id, 2)
  assert.deepEqual(groups[0].rows.map(x => x.id), [1, 2])
})

test('单字及双字等待较长，完整词更快', () => {
  assert.equal(searchDelay(' 周 '), 280)
  assert.equal(searchDelay('晴天'), 280)
  assert.equal(searchDelay('RYD'), 160)
})

test('六种语言均有艺人、分类及匹配说明', async () => {
  for (const locale of ['zh-CN', 'zh-HK', 'zh-TW', 'en', 'ja', 'ko']) {
    const { default: lang } = await import(`../src/i18n/locales/${locale}.js`)
    assert.ok(lang.nav.searchArtist.includes('{artist}'))
    assert.ok(lang.search.albums && lang.search.retry && lang.search.versions.includes('{count}'))
    for (const key of 'exact title initials spelling id lyrics fuzzy artist album alias metadata'.split(' ')) {
      assert.ok(lang.search.reason[key], locale + ' ' + key)
    }
  }
})
