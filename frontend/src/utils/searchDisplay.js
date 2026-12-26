const normalize = s => String(s ?? '').normalize('NFKC').toLowerCase()
const canonical = s => normalize(s).trim().replace(/\s+/gu, ' ')

export const searchDelay = query => Array.from(query.trim()).length <= 2 ? 280 : 160

// 仅折叠显示，不能拿分组键替换播放、下载或收藏使用的歌曲编号。
export function versions(rows) {
  const groups = new Map()
  for (const row of rows) {
    const key = JSON.stringify([row.title, row.artist, row.album].map(canonical))
    if (!groups.has(key)) groups.set(key, { key, primary: row, rows: [] })
    const group = groups.get(key)
    group.rows.push(row)
    if (group.primary.playable === false && row.playable !== false) group.primary = row
  }
  return [...groups.values()]
}

const segmenter = typeof Intl.Segmenter === 'function' ? new Intl.Segmenter() : null
export function highlights(value, query, initials = false) {
  const raw = String(value ?? '')
  const key = normalize(query).trim()
  if (!key) return [{ text: raw, hit: false }]
  const chars = segmenter ? Array.from(segmenter.segment(raw), x => x.segment) : Array.from(raw)
  const folded = chars.map(normalize)
  const text = folded.join('')
  const positions = new Set()
  const start = text.indexOf(key)
  if (start >= 0) {
    let pos = 0
    folded.forEach((part, i) => {
      if (pos < start + key.length && pos + part.length > start) positions.add(i)
      pos += part.length
    })
  } else if (initials && /^[a-z]+$/.test(key)) {
    const entries = folded.flatMap((s, i) => /^[a-z]/.test(s) && !/[a-z]$/.test(folded[i - 1] || '') ? [i] : [])
    if (entries.map(i => folded[i]).join('').startsWith(key)) {
      entries.slice(0, key.length).forEach(i => positions.add(i))
    }
  }
  const result = []
  chars.forEach((char, i) => {
    const hit = positions.has(i)
    if (result.at(-1)?.hit === hit) result.at(-1).text += char
    else result.push({ text: char, hit })
  })
  return result
}
