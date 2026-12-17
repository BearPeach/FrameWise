import { test } from 'node:test'
import assert from 'node:assert/strict'
import { wikiSources, followUpScope, wikiRuns, wikiMarkdown } from './wikiArticle.js'

function citation(mediaId, role = 'DIRECT') {
  return {
    role,
    evidence: {
      id: mediaId + ':v:s0',
      mediaId,
      version: 'v',
      segmentId: 's0',
      title: '第' + mediaId + '课',
      startMs: 0,
      endMs: 14000,
      source: 'OCR',
      quote: 'AQS 使用 CAS',
    },
  }
}
const byId = new Map([
  ['framework', { title: 'AQS' }],
  ['short', { title: 'AQ' }],
  ['op', { title: 'CAS' }],
])
const page = {
  title: '跨课专题',
  summary: '两个来源',
  blocks: [
    { heading: '提及', text: 'AQS', links: ['framework'], citations: [citation(1, 'MENTION')] },
    {
      heading: '核对',
      text: '<img> AQS 使用 CAS',
      links: ['op', 'framework', 'short'],
      citations: [citation(2), citation(1)],
    },
  ],
}
test('引用按播放来源去重，同一时间两门课保留且直接依据优先', () => {
  assert.deepEqual(
    [...wikiSources(page).values()].map((r) => [r.number, r.evidence.mediaId, r.role]),
    [
      [1, 1, 'DIRECT'],
      [2, 2, 'DIRECT'],
    ],
  )
})
test('仅本页来源或显式全库追问，未就绪和超过 100 门课不会静默缩小范围', () => {
  const library = { members: [1, 2, 3].map((mediaId) => ({ mediaId, textStatus: 'READY' })) }
  const refs = wikiSources(page)
  assert.deepEqual(followUpScope(library, refs, false), { ids: [1, 2] })
  assert.deepEqual(followUpScope(library, refs, true), { ids: [1, 2, 3] })
  library.members[2].textStatus = 'PENDING'
  assert.ok(followUpScope(library, refs, true).error)
  assert.deepEqual(followUpScope(library, refs, false).ids, [1, 2])
  library.members.push(
    ...Array.from({ length: 98 }, (_, i) => ({ mediaId: i + 4, textStatus: 'READY' })),
  )
  assert.match(followUpScope(library, refs, true).error, /100/)
  assert.ok(followUpScope({ members: [] }, refs, false).error)
})
test('只解析显式页面链接并保留原文，同名目标不擅自选择', () => {
  const runs = wikiRuns(page.blocks[1], byId)
  assert.equal(runs.map((r) => r.text).join(''), page.blocks[1].text)
  assert.deepEqual(runs.map((r) => r.id).filter(Boolean), ['framework', 'op'])
  const dup = new Map([...byId, ['dup', { title: 'AQS' }]])
  assert.deepEqual(wikiRuns({ links: ['framework', 'dup'], text: 'AQS' }, dup), [{ text: 'AQS' }])
})
test('Markdown 含脚注、时间、反链，原始标签按文本处理，不包含签名地址', () => {
  const local = structuredClone(page)
  local.blocks[0].citations[0].evidence.url = 'private://media'
  const md = wikiMarkdown(local, byId, ['framework'])
  assert.match(md, /\[\^1\]: 第1课 · 00:00 – 00:14/)
  assert.match(md, /引用此页\n\nAQS/)
  assert.doesNotMatch(md, /<img>|private:\/\//)
})
