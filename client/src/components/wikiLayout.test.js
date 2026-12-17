import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { JSDOM } from 'jsdom'
import { compileScript, parse } from 'vue/compiler-sfc'
import {
  wikiIndex,
  wikiProjection,
  wikiPositions,
  fitWiki,
  wikiCache,
  wikiArc,
  MAX_ITEMS,
} from './wikiLayout.js'

function page(id, type, links = []) {
  return { id, type, title: '页面' + id, summary: '摘要', aliases: [], links }
}
const sample = [
  page('index', 'GUIDE', ['A', 'B', 'A', 'missing']),
  page('bridge', 'TOPIC', ['A', 'B', 'CAS']),
  page('A', 'COURSE', ['index', 'Semaphore', 'AQS']),
  page('B', 'COURSE', ['CAS', 'AQS']),
  page('AQS', 'CONCEPT', ['AQS', 'Semaphore', 'bridge']),
  page('Semaphore', 'CONCEPT', ['AQS']),
  page('CAS', 'CONCEPT', ['AQS']),
  page('isolated', 'CONCEPT'),
]

test('wiki links ignore unavailable pages and self-links, merging only reciprocal links', () => {
  const index = wikiIndex(sample)
  const view = wikiProjection(index, index.pages, null)
  assert.deepEqual(
    index.isolated.map((p) => p.id),
    ['isolated'],
  )
  assert.equal(view.pairs.length, 12)
  assert.deepEqual(index.neighbors.get('index'), new Set(['A', 'B']))
  assert.deepEqual(index.neighbors.get('Semaphore'), new Set(['A', 'AQS']))
  const reversed = wikiIndex([...sample].reverse())
  const coordinates = wikiPositions(view, null, false)
  assert.deepEqual(
    coordinates,
    wikiPositions(wikiProjection(reversed, reversed.pages, null), null, false),
  )
  assert.deepEqual(coordinates.get('page:AQS'), { x: 0, y: 0 })
  const fewer = wikiIndex(sample.slice(0, -1))
  const retained = wikiPositions(wikiProjection(fewer, fewer.pages, null), null, false, coordinates)
  for (const [id, p] of retained) assert.deepEqual(p, coordinates.get(id))
})

test('every projected page has a finite unclipped position on wide and narrow canvases', () => {
  for (const compact of [true, false]) {
    for (let count = 1; count <= MAX_ITEMS; count++) {
      const index = wikiIndex(
        Array.from({ length: count }, (_, i) => page('p' + i, 'CONCEPT', ['p2', 'p4'])),
      )
      const view = wikiProjection(index, index.pages, 'p2')
      const positions = wikiPositions(view, 'p2', compact)
      assert.equal(positions.size, count)
      const width = compact ? 335 : 720,
        height = compact ? 357 : 470
      const camera = fitWiki(positions, width, height, compact)
      for (const [key, p] of positions) {
        const x = camera.x + camera.scale * p.x,
          y = camera.y + camera.scale * p.y
        const pad = camera.scale * (compact ? 60 : 75)
        assert.ok(
          x >= pad && x <= width - pad && y >= camera.scale * 42 && y <= height - camera.scale * 65,
        )
        for (const [other, q] of positions) {
          if (other !== key) assert.ok(Math.hypot(q.x - p.x, q.y - p.y) >= 85)
        }
      }
      for (const [a, b] of view.pairs)
        assert.doesNotMatch(wikiArc(positions.get(a), positions.get(b), positions), /NaN|Infinity/)
    }
  }
})

test('thousands of pages drill down to real ids with bounded render cost', () => {
  const index = wikiIndex([
    page('index', 'GUIDE'),
    page('anchor', 'TOPIC'),
    ...Array.from({ length: 2400 }, (_, i) =>
      page('item:' + i, i % 4 ? 'CONCEPT' : 'COURSE', ['anchor']),
    ),
  ])
  const visited = new Set()
  function drill(pages) {
    const map = wikiProjection(index, pages, 'anchor')
    assert.ok(map.items.length <= MAX_ITEMS)
    assert.equal(map.owner.size, pages.length)
    for (const item of map.items) {
      if (!item.id) {
        assert.ok(item.members.length < pages.length)
        drill(item.members)
      } else {
        assert.ok(!visited.has(item.id))
        visited.add(item.id)
      }
    }
  }
  drill(index.pages)
  assert.equal(visited.size, index.pages.length)
})

test('wiki canvas selects, reads, pans, drags and caches per library while preserving filters', async (t) => {
  const dom = new JSDOM('<div id="app"></div>', { url: 'https://example.test/' })
  for (const key of [
    'window',
    'document',
    'SVGElement',
    'Element',
    'HTMLElement',
    'Node',
    'localStorage',
  ]) {
    Object.defineProperty(globalThis, key, { value: dom.window[key], configurable: true })
  }
  const { createApp, nextTick, h, ref } = await import('vue')
  const source = await readFile(new URL('./WikiMap.vue', import.meta.url), 'utf8')
  const { descriptor } = parse(source)
  const compiled = compileScript(descriptor, { id: 'wiki-test', inlineTemplate: true })
    .content.replace(/from (['"])vue\1/g, 'from ' + JSON.stringify(import.meta.resolve('vue')))
    .replace(
      /from (['"])\.\/wikiLayout\.js\1/g,
      'from ' + JSON.stringify(import.meta.resolve('./wikiLayout.js')),
    )
  const { default: WikiMap } = await import(
    'data:text/javascript;base64,' + Buffer.from(compiled).toString('base64')
  )
  const kb = ref(7),
    current = ref('AQS'),
    matches = ref(null),
    nodes = ref(sample)
  const read = []
  const app = createApp({
    render: () =>
      h(WikiMap, {
        kb: kb.value,
        nodes: nodes.value,
        current: current.value,
        matches: matches.value,
        onSelect: (id) => (current.value = id),
        onRead: (id) => read.push(id),
      }),
  })
  app.mount('#app')
  t.after(() => {
    app.unmount()
    dom.window.close()
  })
  const find = (selector) => document.querySelector(selector)
  const count = (selector) => document.querySelectorAll(selector).length
  const button = (label) =>
    [...document.querySelectorAll('button')].find((b) => b.textContent.trim() === label)
  const fire = async (el, type = 'click', x = 0, y = 0) => {
    el.dispatchEvent(
      new window.MouseEvent(type, { bubbles: true, button: 0, detail: 1, clientX: x, clientY: y }),
    )
    await nextTick()
  }
  const first = () => find('[data-wiki-key="page:Semaphore"]')
  const position = () => first().getAttribute('transform')
  const camera = () => find('.field>g').getAttribute('transform')
  assert.equal(count('.orb'), 8)
  assert.equal(count('.wire'), 12)
  const origin = position()
  await fire(first())
  assert.equal(current.value, 'Semaphore')
  await fire(first(), 'dblclick')
  assert.deepEqual(read, ['Semaphore'])
  await fire(button('聚焦当前'))
  assert.equal(count('.orb'), 3)
  await fire(button('课程'))
  assert.equal(count('.orb'), 2)
  await fire(button('孤立页 1'))
  assert.equal(count('.orb'), 1)
  await fire(button('全图'))
  matches.value = ['A', 'B']
  await nextTick()
  assert.equal(count('.orb.hit'), 2)
  await fire(button('仅命中 2'))
  assert.equal(count('.orb'), 2)
  matches.value = null
  await nextTick()
  assert.equal(count('.orb'), 8)
  const initial = camera()
  const stage = find('.map-stage')
  await fire(stage, 'pointerdown')
  await fire(stage, 'pointermove', 90, 12)
  await fire(stage, 'pointerup')
  assert.notEqual(camera(), initial)
  await fire(find('[aria-label="放大"]'))
  assert.equal(find('.percent').textContent.trim(), '125%')
  await fire(find('[aria-label="适配画布"]'))
  assert.equal(camera(), initial)
  await fire(first(), 'pointerdown')
  await fire(stage, 'pointermove', 30, 12)
  await fire(stage, 'pointerup')
  const moved = position()
  assert.notEqual(moved, origin)
  assert.doesNotMatch(localStorage.getItem(localStorage.key(0)), /Semaphore|页面|摘要/)
  kb.value = 8
  await nextTick()
  assert.equal(position(), origin)
  kb.value = 7
  await nextTick()
  assert.equal(position(), moved)
  await fire(find('[aria-label="重置节点布局"]'))
  assert.equal(position(), origin)
  const index = wikiIndex(sample)
  const cache = wikiCache(7, false, wikiProjection(index, index.pages, null).items)
  assert.equal(cache.load().size, 8)
  nodes.value = Array.from({ length: 40 }, (_, i) => page('p' + i, 'CONCEPT'))
  await nextTick()
  const total = count('.orb')
  assert.ok(total <= MAX_ITEMS)
  await fire(find('.amount').parentElement)
  assert.ok(count('.orb') < total)
  await fire(button('← 上一级'))
  assert.equal(count('.orb'), total)
  nodes.value = []
  await nextTick()
  assert.equal(count('.orb'), 0)
})
