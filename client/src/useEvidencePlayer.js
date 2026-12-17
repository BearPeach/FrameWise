import { computed, ref, shallowRef } from 'vue'
import { clipBounds, mergeQueue, validInterval, validatePlayback } from './brain.js'

export function useEvidencePlayer(load, inScope) {
  const queue = shallowRef([])
  const clips = computed(() => mergeQueue(queue.value))
  const index = ref(-1)
  const selected = shallowRef(null)
  const player = shallowRef(null)
  const playback = shallowRef(null)
  const position = ref(0)
  const duration = ref(0)
  const playing = ref(false)
  const busy = ref(false)
  const notice = ref('')
  const error = ref('')
  const queueNotice = ref('')
  const expanding = ref(false)
  const expansionError = ref('')
  const revision = ref(0)
  let request, deadline, frame, bounds, autoplay
  function stopFrame() {
    if (frame != null) cancelAnimationFrame(frame)
    frame = null
  }
  function detach() {
    revision.value++
    expanding.value = false
    expansionError.value = ''
    request?.abort()
    clearTimeout(deadline)
    stopFrame()
    bounds = null
    autoplay = false
    const old = player.value
    player.value = null
    playback.value = null
    playing.value = busy.value = false
    position.value = duration.value = 0
    old?.pause()
    old?.removeAttribute('src')
    old?.load()
  }
  function clear() {
    detach()
    queue.value = []
    selected.value = null
    index.value = -1
    queueNotice.value = notice.value = error.value = ''
  }
  function fail(message) {
    detach()
    error.value = message
  }
  function clearQueue() {
    if (index.value >= 0) exit()
    queue.value = []
    queueNotice.value = ''
  }
  function add(items, orderedPath = false) {
    if (!items.length || items.some((e) => !e || !inScope(e) || !validInterval(e))) {
      queueNotice.value = '片段无效或来源已变更，请重新检索'
      return
    }
    const ids = new Set(items.map((e) => e.id))
    const next = orderedPath ? queue.value.filter((e) => !ids.has(e.id)) : queue.value.slice()
    const moved = next.length !== queue.value.length
    if (moved && index.value >= 0) exit()
    // The same time window can carry both ASR and OCR. Preserve the cited modality
    // without storing signed URLs or the full transcript in the queue.
    for (const { id, mediaId, version, title, segmentId, startMs, endMs, source } of items) {
      if (!next.some((e) => e.id === id))
        next.push({ id, mediaId, version, title, segmentId, startMs, endMs, source })
    }
    const added = next.length - queue.value.length
    queueNotice.value = moved
      ? '已有引文已按路径移至队尾'
      : added
        ? '已加入 ' + added + ' 条引文'
        : '引文已在队列中'
    queue.value = next
    if (index.value >= 0 && clips.value[index.value]?.refs.length !== selected.value.refs.length) {
      exit()
      queueNotice.value = '当前区间已合并，请重新开始连播'
    }
  }
  function remove(i) {
    const deleted = new Set(clips.value[i].refs.map((e) => e.id))
    queue.value = queue.value.filter((item) => !deleted.has(item.id))
    queueNotice.value = ''
    if (index.value < 0) return
    const next = clips.value.findIndex((c) => c.id === selected.value.id)
    if (next < 0 || clips.value[next].refs.length !== selected.value.refs.length) exit()
    else index.value = next
  }
  function exit() {
    index.value = -1
    pause()
    if (busy.value || error.value) {
      detach()
      selected.value = null
      error.value = ''
    }
    notice.value = player.value ? '已退出连播，可继续观看原片' : ''
  }
  async function open(item, at = -1, shouldPlay = true) {
    if (!item) return
    detach()
    selected.value = item
    index.value = at
    error.value = notice.value = ''
    if (!inScope(item)) return fail('该视频不在当前范围，请刷新来源')
    if (item.segmentId && !validInterval(item)) return fail('片段区间无效，请跳过或重新检索')
    const token = revision.value
    request = new AbortController()
    busy.value = true
    autoplay = shouldPlay
    try {
      const data = await load(item, request.signal)
      if (token !== revision.value) return
      if (!inScope(item)) return fail('来源已变更，请刷新知识库')
      playback.value = validatePlayback(item, data)
      deadline = setTimeout(() => {
        if (token === revision.value && busy.value) fail('媒体加载超时，请重试或跳过')
      }, 20000)
    } catch (e) {
      if (token === revision.value) fail(e.message || '无法加载原片')
    }
  }
  async function fullTranscript() {
    const item = selected.value
    if (!item || !playback.value?.partial || expanding.value) return
    const token = revision.value
    expanding.value = true
    expansionError.value = ''
    try {
      const { mediaId, version } = item
      const data = await load({ mediaId, version }, request.signal)
      if (token !== revision.value) return
      if (!inScope(item)) return fail('来源已变更，请刷新知识库')
      // Updating the active video URL would reset playback. Only expand the verified timeline.
      const timeline = validatePlayback(item, data)
      playback.value = { ...playback.value, segments: timeline.segments, partial: false }
    } catch (e) {
      if (token === revision.value) expansionError.value = e.message || '字幕加载失败，请重试'
    } finally {
      if (token === revision.value) expanding.value = false
    }
  }
  function jump(i) {
    return open(clips.value[i], i)
  }
  async function resume() {
    autoplay = true
    const el = player.value
    const token = revision.value
    if (!el || busy.value) return
    notice.value = ''
    try {
      if (index.value >= 0 && (el.currentTime >= bounds.end || el.currentTime < bounds.start))
        el.currentTime = bounds.start
      await el.play()
    } catch (e) {
      if (token !== revision.value || !autoplay) return
      if (e.name === 'NotAllowedError') notice.value = '浏览器已阻止自动播放，请点击播放'
      else fail('视频播放失败，请重试或跳过')
    }
  }
  function pause() {
    autoplay = false
    playing.value = false
    stopFrame()
    player.value?.pause()
  }
  function ready(event) {
    const el = event.target
    if (el !== player.value || !busy.value) return
    clearTimeout(deadline)
    try {
      bounds = clipBounds(selected.value, el.duration)
      duration.value = el.duration
      el.currentTime = bounds.start
      position.value = bounds.start
      busy.value = false
      if (autoplay) void resume()
    } catch (e) {
      fail(e.message)
    }
  }
  function update(event) {
    const el = event.target
    if (el !== player.value || busy.value) return
    if (event.type || Math.abs(el.currentTime - position.value) >= 0.1)
      position.value = el.currentTime
    if (index.value < 0) {
      if (event.type === 'ended') pause()
      return
    }
    if (!playing.value || el.seeking) return
    if (!el.paused && el.currentTime < bounds.start) {
      el.currentTime = position.value = bounds.start
      return
    }
    if (event.type !== 'ended' && (el.paused || el.currentTime < bounds.end)) return
    pause()
    const next = index.value + 1
    if (next < clips.value.length) void jump(next)
    else {
      index.value = -1
      el.currentTime = position.value = bounds.end
      notice.value = '连播已结束'
    }
  }
  function onPlay(event) {
    const el = event.target
    if (el !== player.value || busy.value) return
    if (index.value >= 0 && el.currentTime < bounds.start) el.currentTime = bounds.start
    notice.value = ''
    autoplay = playing.value = true
    stopFrame()
    if (index.value >= 0 && typeof requestAnimationFrame === 'function') {
      const tick = () => {
        update({ target: el })
        if (el === player.value && playing.value && index.value >= 0)
          frame = requestAnimationFrame(tick)
      }
      frame = requestAnimationFrame(tick)
    }
  }
  function onPause(event) {
    const el = event.target
    // Native players can send pause immediately before ended.
    if (el === player.value && !el.ended && el.paused) {
      autoplay = playing.value = false
      stopFrame()
    }
  }
  function onError(event) {
    if (event.target === player.value) fail('原片地址已过期或浏览器不支持此格式，请重新加载或跳过')
  }
  return {
    queue,
    clips,
    player,
    playback,
    expanding,
    expansionError,
    fullTranscript,
    position,
    duration,
    index,
    selected,
    playing,
    busy,
    notice,
    error,
    queueNotice,
    revision,
    clear,
    clearQueue,
    add,
    remove,
    open,
    jump,
    exit,
    pause,
    resume,
    ready,
    update,
    onPlay,
    onPause,
    onError,
  }
}
