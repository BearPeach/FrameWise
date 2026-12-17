import { computed, ref, shallowRef, reactive, watch, onBeforeUnmount } from 'vue'
import { brainRequest } from '../brain.js'
import { useEvidencePlayer } from '../useEvidencePlayer.js'

const readable = (m) => ['PARTIAL', 'READY'].includes(m.textStatus)
const references = (answer) => [...(answer?.hits || []), ...(answer?.graph?.evidence || [])]
const keyOf = (ids) => [...ids].sort((a, b) => a - b).join(',')

export function useAssistant(props) {
  const members = computed(() => props.library.members)
  const availableCourses = computed(() => members.value.filter(readable))
  const allReady = () =>
    availableCourses.value.length > 100 ? [] : availableCourses.value.map((m) => m.mediaId)
  const selected = ref(allReady())
  const sources = computed(() =>
    availableCourses.value.filter((m) => selected.value.includes(m.mediaId)),
  )
  const context = ref(null)
  const pinned = ref(false)
  const scopeKey = computed(() => keyOf(selected.value))
  const scopeFilter = ref('')
  const visibleCourses = computed(() =>
    availableCourses.value.filter((m) =>
      m.title.toLowerCase().includes(scopeFilter.value.trim().toLowerCase()),
    ),
  )
  const scopeLabel = computed(() => {
    if (!sources.value.length) return '选择课程'
    if (sources.value.length === members.value.length) return '全部 ' + sources.value.length + ' 门'
    if (sources.value.length === 1) return sources.value[0].title
    return '已选 ' + sources.value.length + ' / ' + members.value.length + ' 门'
  })

  const query = ref('')
  const busy = ref(false)
  const mode = ref('AUTO')
  const agent = ref(false)
  const compare = ref(false)
  const rerank = ref(false)
  const generate = ref(false)
  const turns = shallowRef([])
  const notice = ref('')
  const playback = ref(false)
  const blocked = computed(
    () =>
      !selected.value.length ||
      selected.value.length > 100 ||
      sources.value.length !== selected.value.length,
  )
  const disabled = computed(
    () =>
      blocked.value ||
      busy.value ||
      !query.value.trim() ||
      (compare.value && sources.value.length < 2),
  )
  const examples = computed(() => {
    // Use only concepts directly linked by the selected course pages, never global summaries.
    const names = new Map(
      props.nodes.filter((n) => n.type === 'CONCEPT').map((n) => [n.id, n.title]),
    )
    const ids = new Set(sources.value.map((m) => 'course-' + m.mediaId))
    const terms = new Set()
    if (context.value?.type === 'CONCEPT') terms.add(context.value.title)
    for (const lesson of props.nodes) {
      if (!ids.has(lesson.id)) continue
      for (const link of lesson.links) {
        const name = names.get(link)
        if (name && name.length <= 32) terms.add(name)
        if (terms.size === 3) break
      }
      if (terms.size === 3) break
    }
    const [a, b, c] = terms
    return [
      a && '哪些片段提到了 ' + a + '？',
      b && a + ' 和 ' + b + ' 有什么关系？',
      c && '课程中如何解释 ' + c + '？',
    ].filter(Boolean)
  })

  const inScope = (item) =>
    sources.value.some((m) => m.mediaId === item.mediaId && m.version === item.version)
  const p = reactive(
    useEvidencePlayer(
      ({ mediaId, version, segmentId, refs }, signal) =>
        brainRequest(
          props.library.id + '/play',
          {
            mediaIds: selected.value,
            mediaId,
            version,
            segmentId,
            refs: refs?.map((e) => e.segmentId),
          },
          signal,
        ),
      inScope,
    ),
  )
  const queued = computed(() => new Set(p.queue.map((x) => x.id)))

  const hits = computed(() => [
    ...turns.value
      .filter((t) => t.scope === scopeKey.value)
      .flatMap((t) => references(t.result?.answer)),
    ...p.queue,
  ])
  let request,
    sequence = 0
  function stop() {
    if (!busy.value) return
    request?.abort()
    busy.value = false
    const pending = turns.value.at(-1)
    if (pending && !pending.result) pending.error = '已停止等待回答。'
  }
  function reset() {
    stop()
    p.clear()
    playback.value = false
    turns.value = []
    query.value = ''
    notice.value = ''
    generate.value = rerank.value = compare.value = false
    agent.value = false
    context.value = null
    pinned.value = false
    scopeFilter.value = ''
    selected.value = allReady()
  }
  function choose(ids, source = null, manual = true) {
    if (keyOf(ids) !== scopeKey.value || context.value?.title !== source?.title) {
      stop()
      compare.value = generate.value = false
    }
    pinned.value = manual
    context.value = source
    selected.value = [...ids]
    if (source || !manual) scopeFilter.value = ''
    notice.value = ''
  }
  function followPage(source) {
    if (source?.ids?.length) choose(source.ids, source)
    else choose(allReady(), null, false)
  }
  function selectAll() {
    const ids = new Set(selected.value)
    for (const course of visibleCourses.value) {
      if (ids.size >= 100) break
      ids.add(course.mediaId)
    }
    choose([...ids])
  }
  function toggle(id) {
    choose(
      selected.value.includes(id)
        ? selected.value.filter((i) => i !== id)
        : [...selected.value, id],
    )
  }
  function restore(t) {
    choose(t.ids, t.context)
  }
  watch(
    scopeKey,
    () => {
      p.clear()
      playback.value = false
    },
    { flush: 'sync' },
  )
  // Only a version/availability change invalidates existing references. A poll or rename does not.
  watch(
    () => props.library.members.map((m) => [m.mediaId, m.version, readable(m)]),
    (next, prev) => {
      const versions = new Map(next.filter((row) => row[2]).map(([id, v]) => [id, v]))
      const used = new Set([...selected.value, ...turns.value.flatMap((t) => t.ids)])
      if (
        prev.some(
          ([id, v, ok]) => ok && used.has(id) && (!versions.has(id) || versions.get(id) !== v),
        )
      ) {
        reset()
        selected.value = []
        pinned.value = true
        notice.value = '课程已移出或版本已变化。已清除旧引文，请重新选择范围。'
      } else if (
        !pinned.value &&
        !turns.value.length &&
        !query.value &&
        !p.selected &&
        !p.queue.length
      )
        selected.value = allReady()
    },
  )
  function open(item, index = -1) {
    if (!item || !inScope(item)) return
    playback.value = true
    void p.open(item, index)
  }
  function start(index) {
    open(p.clips[index], index)
  }
  function back() {
    p.pause()
    playback.value = false
  }
  function history() {
    const previous = []
    for (const t of [...turns.value].reverse()) {
      if (t.scope !== scopeKey.value || t.context?.title !== context.value?.title) break
      if (t.result && !t.browse) previous.unshift(t.question)
      if (previous.length === 3) break
    }
    return previous
  }
  async function submit(browse = false) {
    if (busy.value || blocked.value || (!browse && disabled.value)) return
    const req = (request = new AbortController())
    const term = query.value.trim()
    const body = { mediaIds: sources.value.map((m) => m.mediaId), query: term }
    if (!browse)
      Object.assign(body, {
        mode: agent.value ? 'AUTO' : mode.value,
        strategy: agent.value ? 'AGENT' : 'WORKFLOW',
        compare: compare.value,
        rerank: rerank.value,
        generate: !agent.value && generate.value,
        history: history(),
        context: context.value?.hint || '',
      })
    const turn = reactive({
      id: ++sequence,
      question: term,
      browse,
      agent: !browse && agent.value,
      scope: scopeKey.value,
      label: scopeLabel.value,
      ids: body.mediaIds,
      context: context.value,
    })
    busy.value = true
    notice.value = ''
    query.value = ''
    turns.value = [...turns.value.slice(-19), turn]
    try {
      const data = await brainRequest(
        props.library.id + (browse ? '/graph' : '/assistant'),
        body,
        req.signal,
      )
      if (req.signal.aborted) return
      const result = browse ? { answer: { graph: data, hits: [], claims: [] } } : data
      if (!result?.answer || !references(result.answer).every(inScope))
        throw new Error('课程范围已变化，请刷新后重试。')
      turn.result = result
    } catch (e) {
      if (!req.signal.aborted) turn.error = e.message || '暂时没有收到回答，请重试。'
    } finally {
      if (!req.signal.aborted) busy.value = false
    }
  }
  onBeforeUnmount(() => {
    stop()
    p.clear()
  })
  return {
    members,
    availableCourses,
    selected,
    sources,
    scopeKey,
    scopeLabel,
    scopeFilter,
    visibleCourses,
    context,
    pinned,
    examples,
    notice,
    query,
    busy,
    mode,
    agent,
    compare,
    generate,
    rerank,
    turns,
    blocked,
    disabled,
    p,
    queued,
    hits,
    playback,
    stop,
    reset,
    choose,
    followPage,
    selectAll,
    toggle,
    restore,
    open,
    start,
    back,
    submit,
  }
}
