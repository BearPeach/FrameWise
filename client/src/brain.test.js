import test from 'node:test'
import assert from 'node:assert/strict'
import { reactive } from 'vue'
import { mergeQueue, clipBounds, validatePlayback, resolvePath, interval } from './brain.js'
import { useEvidencePlayer } from './useEvidencePlayer.js'
const a = {
  id: 'a',
  mediaId: 1,
  version: 'v1',
  segmentId: 's1',
  startMs: 10000,
  endMs: 20000,
  title: '课程 A',
}
const a2 = { ...a, id: 'a2', segmentId: 's2', startMs: 18000, endMs: 25000 }
const b = { ...a, id: 'b', mediaId: 2, title: '课程 B' }
const data = (s) => ({ url: 'test-' + s.mediaId, segments: s.mediaId === 1 ? [a, a2] : [b] })

test('subsecond speech references do not collapse to equal display endpoints', () => {
  assert.equal(interval({ startMs: 61300, endMs: 61875 }), '01:01.3 – 01:01.875')
  assert.equal(interval(a), '00:10 – 00:20')
})

test('merge only touching consecutive clips of one media version, retaining original citations', () => {
  const merged = mergeQueue([a, a2, b])
  assert.deepEqual(
    merged.map((s) => [s.mediaId, s.startMs, s.endMs, s.refs.map((e) => e.id)]),
    [
      [1, 10000, 25000, ['a', 'a2']],
      [2, 10000, 20000, ['b']],
    ],
  )
  assert.equal(mergeQueue([a, b, a2]).length, 3)
  assert.equal(mergeQueue([a, { ...a2, version: 'v2' }]).length, 2)
  assert.equal(mergeQueue([a, { ...a2, startMs: 20000 }]).length, 1)
  assert.equal(mergeQueue([a, { ...a2, startMs: 20001 }]).length, 2)
  assert.deepEqual(clipBounds({ ...a, startMs: -100 }, 18), { start: 0, end: 18 })
  assert.throws(() => clipBounds(a, 9), /超出/)
  assert.throws(() => validatePlayback(merged[0], { url: 'x', segments: [a] }), /失效/)
  assert.throws(() => validatePlayback(b, data(a)), /变更/)
})

test('relations require evidence for every edge in path order', () => {
  const path = { edgeIds: ['X', 'Y'], evidenceIds: ['b', 'a'] }
  const graph = {
    edges: [
      { id: 'X', evidenceIds: ['b'] },
      { id: 'Y', evidenceIds: ['a'] },
    ],
    evidence: [a, b],
  }
  assert.deepEqual(resolvePath(path, graph), [b, a])
  assert.deepEqual(resolvePath(path, { ...graph, evidence: [a] }), [])
  assert.deepEqual(resolvePath(path, { ...graph, edges: graph.edges.slice(1) }), [])
})

function setup(t, load = async (item) => data(item)) {
  const p = reactive(useEvidencePlayer(load, () => true))
  t.after(() => p.clear())
  p.add([a, a2, b])
  return p
}
test('expand verified nearby subtitles without replacing the playing stream', async (t) => {
  const p = setup(t, async (item) =>
    item.segmentId ? { url: 'playing', segments: [a], partial: true } : data(item),
  )
  await p.open(a)
  const revision = p.revision
  await p.fullTranscript()
  assert.equal(p.playback.url, 'playing')
  assert.equal(p.revision, revision)
  assert.equal(p.playback.segments.length, 2)
  assert.equal(p.playback.partial, false)
})

test('late full timeline cannot overwrite the next course', async (t) => {
  let release
  const p = setup(t, async (item) =>
    item.segmentId
      ? { ...data(item), partial: true }
      : new Promise((resolve) => {
          release = resolve
        }),
  )
  await p.open(a)
  const pending = p.fullTranscript()
  await p.open(b)
  release(data(a))
  await pending
  assert.equal(p.playback.url, 'test-2')
  assert.equal(p.playback.partial, true)
})

function attach(p, duration = 60) {
  const el = {
    duration,
    paused: true,
    ended: false,
    play() {
      this.paused = false
      p.onPlay({ target: this })
      return Promise.resolve()
    },
    pause() {
      this.paused = true
      p.onPause({ target: this })
    },
    removeAttribute() {},
    load() {},
  }
  p.player = el
  p.ready({ target: el })
  return el
}
test('pause holds the current clip, duplicate end notifications have no effect, queue tail pauses', async (t) => {
  const loaded = []
  const p = setup(t, async (e) => {
    loaded.push(e.mediaId)
    return data(e)
  })
  await p.jump(0)
  const el = attach(p)
  assert.equal(el.currentTime, 10)
  assert.equal(p.playing, true)
  el.pause()
  el.currentTime = 25
  p.update({ target: el })
  assert.equal(p.index, 0)
  await p.resume()
  el.currentTime = 24.9
  p.update({ target: el })
  assert.equal(p.index, 0)
  el.currentTime = 25
  p.update({ target: el })
  p.update({ target: el, type: 'ended' })
  await Promise.resolve()
  assert.deepEqual(loaded, [1, 2])
  const last = attach(p, 18)
  assert.equal(last.currentTime, 10)
  last.ended = true
  last.pause()
  p.update({ target: last, type: 'ended' })
  assert.equal(p.playing, false)
  assert.equal(last.currentTime, 18)
  assert.equal(p.index, -1)
  assert.match(p.notice, /结束/)
})
test('removing earlier clip, removing active clip and exiting preserve ordinary playback controls', async (t) => {
  const p = setup(t)
  await p.jump(1)
  const el = attach(p)
  p.remove(0)
  assert.equal(p.index, 0)
  assert.equal(p.playing, true)
  p.remove(0)
  assert.equal(p.index, -1)
  assert.equal(p.playing, false)
  await p.resume()
  el.currentTime = 26
  p.update({ target: el })
  assert.equal(p.playing, true)
  assert.equal(el.currentTime, 26)
})
test('rapid source changes ignore stale responses and events, queued entries never carry a playback URL', async (t) => {
  const waits = []
  const p = setup(t, (item, signal) => new Promise((resolve) => waits.push({ signal, resolve })))
  const first = p.jump(0)
  const second = p.jump(1)
  assert.ok(waits[0].signal.aborted)
  waits[1].resolve(data(b))
  await second
  const el = attach(p)
  waits[0].resolve(data(a))
  await first
  assert.equal(p.playback.url, 'test-2')
  assert.equal(p.selected.mediaId, 2)
  assert.equal('url' in p.queue[0], false)
  const third = p.jump(0)
  p.clear()
  waits[2].resolve(data(a))
  await third
  p.update({ target: el, type: 'ended' })
  assert.equal(p.playback, null)
  assert.equal(p.queue.length, 0)
})
test('stale sources and invalid intervals fail closed, autoplay denial can be resumed manually', async (t) => {
  const p = setup(t)
  await p.open({ ...a, version: 'v2' })
  assert.match(p.error, /变更/)
  await p.open({ ...a, endMs: 10 })
  assert.match(p.error, /无效/)
  await p.jump(0)
  const el = {
    duration: 90,
    play: () => Promise.reject(new DOMException('denied', 'NotAllowedError')),
    pause() {},
    removeAttribute() {},
    load() {},
  }
  p.player = el
  p.ready({ target: el })
  await Promise.resolve()
  assert.match(p.notice, /阻止/)
  assert.equal(p.index, 0)
  el.play = () => {
    p.onPlay({ target: el })
    return Promise.resolve()
  }
  await p.resume()
  assert.equal(p.playing, true)
  p.exit()
  assert.equal(p.index, -1)
})
test('a path replaces prior out-of-order picks, and a bridging interval consolidates both neighbours', (t) => {
  const p = setup(t)
  p.clearQueue()
  p.add([b])
  p.add([a, b], true)
  assert.deepEqual(
    p.queue.map((e) => e.id),
    ['a', 'b'],
  )
  const later = { ...a, id: 'later', startMs: 24000, endMs: 31000 }
  const clips = mergeQueue([a, later, a2])
  assert.equal(clips.length, 1)
  assert.deepEqual(clips[0].refs, [a, later, a2])
})
