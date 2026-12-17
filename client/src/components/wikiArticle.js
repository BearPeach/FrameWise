import { interval } from '../brain.js'

// The same segment can occur in several blocks. Time alone is not a source identity.
export function wikiSources(page) {
  const refs = new Map()
  for (const section of page?.blocks || []) {
    for (const citation of section.citations) {
      const key = citation.evidence.id
      const prior = refs.get(key)
      if (!prior || (prior.role === 'MENTION' && citation.role === 'DIRECT')) {
        refs.set(key, { ...citation, number: prior?.number ?? refs.size + 1 })
      }
    }
  }
  return refs
}

export function followUpScope(library, refs, all) {
  const ids = all
    ? library.members.map((m) => m.mediaId)
    : [...new Set([...refs.values()].map((ref) => ref.evidence.mediaId))]
  const ready = new Set(
    library.members
      .filter((m) => ['READY', 'PARTIAL'].includes(m.textStatus))
      .map((m) => m.mediaId),
  )
  if (!ids.length) return { error: '当前范围暂无可用来源' }
  if (ids.length > 100) return { error: '问答最多支持 100 门课，请在 AI 助手中选择课程' }
  if (!ids.every((id) => ready.has(id))) return { error: '所选范围含未就绪的课程，请等待索引完成' }
  return { ids }
}

// Resolve only explicit links supplied by the article. Video text is never HTML.
export function wikiRuns(block, byId) {
  const targets = new Map()
  for (const id of block.links) {
    const title = byId.get(id)?.title
    if (title) targets.set(title, targets.has(title) ? null : id)
  }
  const options = [...targets].filter(([, id]) => id).sort(([a], [b]) => b.length - a.length)
  const runs = []
  let start = 0
  while (start < block.text.length) {
    let next = block.text.length,
      label,
      link
    for (const [title, id] of options) {
      const pos = block.text.indexOf(title, start)
      if (pos >= 0 && pos < next) {
        next = pos
        label = title
        link = id
      }
    }
    if (next > start) runs.push({ text: block.text.slice(start, next) })
    if (!link) break
    runs.push({ text: label, id: link })
    start = next + label.length
  }
  return runs
}

const escapeMd = (value) =>
  value
    .replace(/([\\\[\]*_#<>!|~])/g, '\\$1')
    .replaceAll(String.fromCharCode(96), '\\' + String.fromCharCode(96))
    .replace(/\n/g, '  \n')
export function wikiMarkdown(page, byId, incoming) {
  const refs = wikiSources(page)
  const lines = ['# ' + escapeMd(page.title), escapeMd(page.summary)]
  const labels = (ids) =>
    ids
      .map((id) => byId.get(id)?.title)
      .filter(Boolean)
      .map(escapeMd)
      .join('、')
  for (const block of page.blocks) {
    lines.push(
      '## ' + escapeMd(block.heading),
      escapeMd(block.text) +
        [...new Set(block.citations.map((c) => '[^' + refs.get(c.evidence.id).number + ']'))].join(
          '',
        ),
    )
    if (block.links.length) lines.push('相关页面　' + labels(block.links))
  }
  if (incoming.length) lines.push('## 引用此页', labels(incoming))
  if (refs.size) lines.push('## 原片证据')
  for (const { evidence: e, role, number } of refs.values()) {
    lines.push(
      '[^' +
        number +
        ']: ' +
        escapeMd(e.title) +
        ' · ' +
        interval(e) +
        ' · ' +
        e.source +
        ' · ' +
        (role === 'DIRECT' ? '直接依据' : '仅提及') +
        '　' +
        escapeMd(e.quote).replaceAll('\n', '\n    '),
    )
  }
  return lines.join('\n\n') + '\n'
}
