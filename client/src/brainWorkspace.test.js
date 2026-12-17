import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { JSDOM } from 'jsdom'
import { compileScript, parse } from 'vue/compiler-sfc'

// Exercise Vue's DOM updates against synthetic courses without a server or media files.
async function componentUrl(url) {
  const { descriptor } = parse(await readFile(url, 'utf8'))
  let source = compileScript(descriptor, {
    id: 'brain-test',
    inlineTemplate: true,
  }).content.replace(/import ['"]\.\/(?:brain|wiki|assistant)\.css['"]/g, '')
  for (const match of source.matchAll(/from ['"]([^'"]+)['"]/g)) {
    const spec = match[1]
    const resolved = spec.endsWith('.vue')
      ? await componentUrl(new URL(spec, url))
      : spec === 'vue'
        ? import.meta.resolve('vue')
        : new URL(spec, url).href
    source = source.replaceAll(match[0], 'from ' + JSON.stringify(resolved))
  }
  return 'data:text/javascript;base64,' + Buffer.from(source).toString('base64')
}

test('cross-course search, relationship evidence, path queue and source invalidation', async (t) => {
  const dom = new JSDOM('<main id="app"></main>', { url: 'https://example.test/' })
  for (const key of [
    'window',
    'document',
    'Document',
    'ShadowRoot',
    'SVGElement',
    'Element',
    'HTMLElement',
    'Node',
    'localStorage',
  ]) {
    Object.defineProperty(globalThis, key, { value: dom.window[key], configurable: true })
  }
  const { createApp, nextTick } = await import('vue')
  window.innerWidth = 1250
  window.matchMedia = () => ({ matches: false })
  window.HTMLDialogElement.prototype.showModal = function () {
    this.open = true
  }
  window.HTMLDialogElement.prototype.close = function () {
    this.open = false
  }
  const { default: Workspace } = await import(
    await componentUrl(new URL('./components/BrainWorkspace.vue', import.meta.url))
  )
  const members = [1, 2].map((mediaId) => ({
    mediaId,
    title: '课程' + mediaId,
    version: 'v',
    textStatus: 'READY',
    graphStatus: 'READY',
    vectorStatus: 'READY',
  }))
  const evidence = members.map((m, i) => ({
    ...m,
    id: 'e' + i,
    startMs: 10000,
    endMs: 20000,
    segmentId: 's1',
    quote: '原话' + i,
    source: 'OCR',
    ocrTexts: [],
  }))
  const graph = {
    nodes: ['A', 'B', 'C'].map((id, i) => ({
      id,
      name: id,
      evidenceIds: i === 1 ? ['e0', 'e1'] : ['e' + i / 2],
    })),
    edges: [
      { id: 'x', from: 'A', to: 'B', predicate: '依赖', evidenceIds: ['e0'] },
      { id: 'y', from: 'B', to: 'C', predicate: '使用', evidenceIds: ['e1'] },
    ],
    evidence,
    paths: [{ edgeIds: ['x', 'y'], evidenceIds: ['e0', 'e1'] }],
    warnings: [],
  }
  const requests = []
  const wikiNodes = [
    { id: 'index', type: 'GUIDE', title: '测试', summary: '导览', links: ['aqs'] },
    { id: 'aqs', type: 'CONCEPT', title: 'AQS', summary: '概念', links: [] },
  ]
  globalThis.fetch = async (url, options) => {
    requests.push([url, options.body && JSON.parse(options.body)])
    if (url.endsWith('/wiki/graph'))
      return Response.json({
        code: 0,
        message: '成功',
        data: { version: 'book', nodes: wikiNodes },
      })
    if (url.includes('/wiki/pages/') && !url.endsWith('/play')) {
      const node = wikiNodes.find((n) => url.endsWith('/' + n.id))
      return Response.json({
        code: 0,
        message: '成功',
        data: {
          version: 'book',
          backlinks: node.id === 'index' ? [] : ['index'],
          page: {
            ...node,
            blocks: [
              {
                heading: '原文',
                text: 'AQS',
                links: node.links,
                citations: [{ evidence: evidence[1], role: 'DIRECT' }],
              },
            ],
          },
        },
      })
    }
    if (url.endsWith('/play')) {
      const id = requests.at(-1)[1].mediaId
      return Response.json({
        code: 0,
        message: '成功',
        data: {
          url: 'https://example.test/' + id,
          segments: evidence.filter((e) => e.mediaId === id).map((e) => ({ ...e, source: 'ASR' })),
        },
      })
    }
    const data = url.endsWith('/libraries')
      ? [
          { id: 1, name: '测试', members },
          { id: 2, name: '隔离库', members },
        ]
      : {
          graph,
          hits: evidence,
          claims: [{ kind: 'INFERENCE', text: '跨课程推断', evidenceIds: ['e0', 'e1'] }],
          warnings: [],
        }
    if (url.endsWith('/assistant')) {
      const request = requests.at(-1)[1]
      if (request.query === '待取消')
        await new Promise((resolve) =>
          options.signal.addEventListener('abort', resolve, { once: true }),
        )
      const answer =
        request.mediaIds.length === 1 ? { ...data, hits: [evidence[1]], graph: null } : data
      if (request.query === '超时多少秒？') {
        answer.hits = []
        answer.graph = null
        answer.claims = [{ kind: 'REFUSAL', text: '未找到时长数据', evidenceIds: [] }]
      }
      return Response.json({
        code: 0,
        message: '成功',
        data: {
          answer,
          steps: [{ title: '检索', detail: '已核验' }],
          effectiveQuery: request.query,
        },
      })
    }
    if (url.endsWith('/graph')) return Response.json({ code: 0, message: '成功', data: graph })
    return Response.json({ code: 0, message: '成功', data })
  }
  const app = createApp(Workspace, { videos: [] })
  t.after(() => {
    app.unmount()
    dom.window.close()
  })
  app.mount('#app')
  const find = (selector) => document.querySelector(selector)
  const button = (label) =>
    [...document.querySelectorAll('button')].find((el) => el.textContent.trim() === label)
  const flush = async () => {
    await new Promise((resolve) => setImmediate(resolve))
    await nextTick()
  }
  await flush()
  assert.equal(button('Wiki 图谱').getAttribute('aria-pressed'), 'true')
  assert.ok(find('.wiki-map'))
  assert.equal(document.querySelectorAll('.vb-member input:checked').length, 0)
  button('阅读全文 ↗').click()
  await flush()
  find('.vw-inline').click()
  await flush()
  assert.equal(find('.vw-reader h2').textContent, 'AQS')
  assert.match(find('.vw-rail').textContent, /引用此页/)
  const media = window.HTMLMediaElement.prototype
  media.load = () => {}
  media.pause = function () {
    this.dispatchEvent(new window.Event('pause'))
  }
  media.play = async function () {
    this.dispatchEvent(new window.Event('play'))
  }
  find('.vw-cite').click()
  await flush()
  assert.match(requests.at(-1)[0], /wiki\/pages\/aqs\/play$/)
  assert.equal(requests.at(-1)[1].mediaId, 2)
  assert.equal(requests.at(-1)[1].fingerprint, 'book')
  assert.equal(document.querySelectorAll('.vb-member input:checked').length, 0)
  button('关闭回放 ×').click()
  await flush()
  const label = (name) => find('button[aria-label="' + name + '"]')
  const send = async (text) => {
    const input = find('.va-compose textarea')
    input.value = text
    input.dispatchEvent(new window.Event('input'))
    await nextTick()
    label('发送问题').click()
    await flush()
  }
  const escape = async () => {
    window.dispatchEvent(new window.KeyboardEvent('keydown', { key: 'Escape', cancelable: true }))
    await flush()
  }
  assert.equal(button('跨视频问答'), undefined)
  assert.equal(document.querySelectorAll('.vb-sections button').length, 3)
  const before = requests.length
  const range = document.createRange()
  range.selectNodeContents(find('.vw-reader h2'))
  window.getSelection().addRange(range)
  document.dispatchEvent(new window.Event('selectionchange'))
  await nextTick()
  button('引用选文提问').click()
  await flush()
  assert.match(find('.va-context').textContent, /选文 · AQS/)
  label('移除上下文').click()
  await nextTick()
  assert.equal(find('.va-context'), null)
  find('.vw-ask button').click()
  await flush()
  assert.equal(requests.length, before)
  assert.equal(button('Wiki 文档').getAttribute('aria-pressed'), 'true')
  assert.ok(label('发送问题').disabled)
  assert.equal(find('.vb-queue'), null)
  assert.equal(find('.course-admin'), null)
  assert.doesNotMatch(find('.va-panel').textContent, /添加课程|移出|重建|向量索引/)
  assert.match(find('.va-context').textContent, /AQS/)
  find('.vb-scope-toggle').click()
  await nextTick()
  assert.equal(document.querySelectorAll('.vb-member input:checked').length, 1)
  assert.equal(find('.vb-member input:checked').value, '2')
  await send('它是什么')
  assert.equal(find('.va-answer-head strong').textContent, 'FrameWise')
  assert.equal(requests.at(-1)[1].context, 'AQS')
  assert.deepEqual(requests.at(-1)[1].mediaIds, [2])
  assert.equal(requests.at(-1)[1].strategy, 'WORKFLOW')
  assert.equal(button('快速问答').getAttribute('aria-pressed'), 'true')
  const input = find('.va-compose textarea')
  input.value = '暂存草稿'
  input.dispatchEvent(new window.Event('input'))
  label('全屏问答').click()
  await flush()
  assert.ok(find('.va-full'))
  assert.equal(find('.va-full .va-answer-head strong').textContent, 'FrameWise')
  assert.equal(document.documentElement.style.overflow, 'hidden')
  await escape()
  assert.equal(find('.va-full'), null)
  await escape()
  assert.ok(find('.va-launch'))
  assert.equal(document.documentElement.style.overflow, '')
  button('课程管理').click()
  await nextTick()
  assert.equal(find('.course-admin input[type=checkbox]'), null)
  assert.equal(document.querySelectorAll('.course-admin tbody tr').length, 2)
  assert.match(find('.course-admin').textContent, /向量索引/)
  const filter = find('.course-admin input[type=search]')
  filter.value = '课程2'
  filter.dispatchEvent(new window.Event('input'))
  await nextTick()
  assert.equal(document.querySelectorAll('.course-admin tbody tr').length, 1)
  assert.match(find('.course-admin tbody').textContent, /课程2/)
  find('.course-admin .remove').click()
  await nextTick()
  assert.match(find('dialog[open]').textContent, /移出「课程2」/)
  button('取消').click()
  find('.va-launch').click()
  await flush()
  assert.equal(input.value, '暂存草稿')
  assert.match(find('.va-context').textContent, /AQS/)
  find('.vb-scope-toggle').click()
  await nextTick()
  assert.equal(document.querySelectorAll('.vb-member input:checked').length, 1)
  button('全选').click()
  await nextTick()
  assert.equal(document.querySelectorAll('.vb-member input:checked').length, 2)
  assert.equal(find('.va-context'), null)
  const atSwitch = requests.length
  button('深度思考').click()
  await nextTick()
  assert.equal(requests.length, atSwitch)
  assert.match(find('.va-cost').textContent, /可能产生费用/)
  assert.equal(button('深度思考').getAttribute('aria-pressed'), 'true')
  await send('A 和 C 的关系')
  assert.match(requests.at(-1)[0], /\/assistant$/)
  assert.deepEqual(requests.at(-1)[1].history, [])
  assert.equal(requests.at(-1)[1].strategy, 'AGENT')
  assert.equal(requests.at(-1)[1].mode, 'AUTO')
  assert.match(find('.va-steps').textContent, /深度思考记录/)
  assert.deepEqual(requests.at(-1)[1].mediaIds, [1, 2])
  assert.equal(requests.at(-1)[1].generate, false)
  assert.match(find('.vb-answer').textContent, /跨课程推断/)
  await send('为什么？')
  assert.deepEqual(requests.at(-1)[1].history, ['A 和 C 的关系'])
  assert.equal(document.querySelectorAll('.va-turn').length, 3)
  find('.va-relations').click()
  await nextTick()
  assert.equal(find('.vb-origin').textContent.trim(), 'B')
  assert.equal(document.querySelectorAll('.vb-neighbour').length, 2)
  assert.equal(document.querySelectorAll('.vb-graph .vb-evidence').length, 2)
  find('.vb-neighbour').click()
  await nextTick()
  assert.equal(find('.vb-origin').textContent.trim(), 'A')
  find('.vb-edge-hit').dispatchEvent(new window.Event('click'))
  await nextTick()
  assert.equal(document.querySelectorAll('.vb-graph .vb-evidence').length, 1)
  button('按路径加入队列').click()
  await nextTick()
  assert.equal(document.querySelectorAll('.vb-clip').length, 2)
  label('全屏问答').click()
  await nextTick()
  assert.equal(document.querySelectorAll('.vb-clip').length, 2)
  button('连续播放').click()
  await flush()
  const video = find('.va-panel video')
  assert.equal(requests.at(-1)[1].mediaId, 1)
  Object.defineProperty(video, 'duration', { value: 60 })
  Object.defineProperty(video, 'paused', { value: false })
  video.dispatchEvent(new window.Event('loadedmetadata'))
  await flush()
  assert.equal(video.currentTime, 10)
  assert.match(find('.va-panel .vb-timeline .vb-caption').textContent, /OCR/)
  assert.ok(find('.vb-now'))
  video.currentTime = 20
  video.dispatchEvent(new window.Event('timeupdate'))
  await flush()
  assert.equal(requests.at(-1)[1].mediaId, 2)
  assert.notEqual(find('video'), video)
  await nextTick()
  find('.vb-member input').click()
  await nextTick()
  assert.equal(find('.vb-clip'), null)
  assert.equal(find('video'), null)
  assert.equal(find('.vb-graph'), null)
  assert.equal(find('.va-turn:last-child .vb-evidence'), null)
  assert.match(find('.vb-evidence').textContent, /课程2/)
  assert.doesNotMatch(find('.vb-evidence').textContent, /课程1/)
  await escape()
  label('收起助手').click()
  await nextTick()
  // Index failures are actionable only in management. Selection is limited to readable courses.
  members[0].textStatus = 'FAILED'
  members[1].vectorStatus = 'RUNNING'
  assert.equal(filter.value, '课程2')
  filter.value = ''
  filter.dispatchEvent(new window.Event('input'))
  button('课程管理').click()
  await nextTick()
  find('button[aria-label="刷新课程状态"]').click()
  await flush()
  button('需处理 1').click()
  await nextTick()
  assert.match(find('.course-admin tbody').textContent, /课程1/)
  assert.ok(button('重建'))
  button('处理中 1').click()
  await nextTick()
  assert.match(find('.course-admin tbody').textContent, /课程2/)
  assert.equal(button('重建'), undefined)
  button('单课提问 ↗').click()
  await nextTick()
  assert.equal(button('课程管理').getAttribute('aria-pressed'), 'true')
  assert.match(find('.va-context').textContent, /单课/)
  if (!find('.vb-member input')) find('.vb-scope-toggle').click()
  await nextTick()
  assert.equal(document.querySelectorAll('.vb-member input').length, 1)
  assert.equal(find('.vb-member input:checked').value, '2')
  await send('待取消')
  label('停止等待回答').click()
  await flush()
  assert.match(find('.va-turn:last-child').textContent, /停止等待/)
  await send('新问题')
  assert.deepEqual(requests.at(-1)[1].history, [])
  for (const query of ['第2问', '第3问', '第4问', '第5问']) await send(query)
  assert.deepEqual(requests.at(-1)[1].history, ['第2问', '第3问', '第4问'])
  label('新对话').click()
  await nextTick()
  assert.equal(find('.va-turn'), null)
  await send('独立提问')
  assert.deepEqual(requests.at(-1)[1].history, [])
  await send('超时多少秒？')
  const submitted = requests.length
  assert.match(find('.va-turn:last-child').textContent, /依据不足.*未找到时长数据/)
  const retry = button('修改问题')
  assert.equal(retry.disabled, false)
  retry.click()
  await nextTick()
  assert.equal(find('.va-compose textarea').value, '超时多少秒？')
  assert.equal(retry.disabled, true)
  assert.equal(requests.length, submitted)
  members[1].version = 'v2'
  label('刷新课程状态').click()
  await flush()
  assert.equal(find('.va-turn'), null)
  assert.match(find('.va-panel').textContent, /课程已移出或版本已变化/)
  const kb = find('select[aria-label=当前知识库]')
  kb.value = '2'
  kb.dispatchEvent(new window.Event('change'))
  await flush()
  assert.equal(find('.va-turn'), null)
  assert.ok(find('.va-launch'))
  assert.equal(find('.va-context'), null)
})
