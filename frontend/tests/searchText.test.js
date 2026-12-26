import assert from 'node:assert/strict'
import { test } from 'node:test'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from 'vue/compiler-sfc'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'

// 编译真实组件，使用本地模块地址替代 Vite 的别名，不需要启动网络服务。
test('标题组件渲染原始大小写、首字母和转义后的歌词片段', async () => {
  const filename = 'SearchText.vue'
  const source = readFileSync(new URL('../src/components/' + filename, import.meta.url), 'utf8')
  const { descriptor } = parse(source, { filename })
  const code = compileScript(descriptor, { id: 'search', inlineTemplate: true }).content
    .replaceAll(/from ['"]vue['"]/g, 'from "' + import.meta.resolve('vue') + '"')
    .replace('@/utils/searchDisplay.js', new URL('../src/utils/searchDisplay.js', import.meta.url).href)
  const { default: component } = await import('data:text/javascript;base64,' + Buffer.from(code).toString('base64'))
  const render = props => renderToString(createSSRApp(component, props))
  const title = await render({ text: 'Rage Your Dream', query: 'RYD', initials: true })
  assert.deepEqual([...title.matchAll(/<mark>(.*?)<\/mark>/g)].map(m => m[1]), ['R', 'Y', 'D'])
  const excerpt = await render({ text: '<img src=x>小苹果', query: '小苹果' })
  assert.ok(!excerpt.includes('<img') && excerpt.includes('&lt;img') && excerpt.includes('<mark>小苹果</mark>'))
})
