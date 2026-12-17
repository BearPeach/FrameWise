import { apiRequest, captureAuthSession } from './api.js'

export async function brainRequest(path, body, signal, method = body ? 'POST' : 'GET') {
  const current = captureAuthSession()
  const response = await apiRequest('/analysis/kb/' + path, {
    method,
    signal,
    cache: 'no-store',
    timeoutMs: body?.strategy === 'AGENT' ? 100000 : body?.generate ? 90000 : 30000,
    ...(body && { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }),
  })
  if (!response.ok) {
    const message = await response.text()
    throw new Error(message || '操作失败，请刷新知识库后重试')
  }
  const data = await response.json()
  if (signal?.aborted || !current()) throw new DOMException('请求已取消', 'AbortError')
  return data
}

export function formatEvidenceTime(ms) {
  const seconds = Math.max(0, Math.floor(Number(ms) / 1000))
  const hours = Math.floor(seconds / 3600)
  const parts = [Math.floor((seconds % 3600) / 60), seconds % 60]
  if (hours) parts.unshift(hours)
  return parts.map((n) => String(n).padStart(2, '0')).join(':')
}

export function interval(item) {
  const precise = (ms) => {
    const remainder = Math.round(ms) % 1000
    return (
      formatEvidenceTime(Math.round(ms)) +
      (remainder > 0 ? '.' + String(remainder).padStart(3, '0').replace(/0+$/, '') : '')
    )
  }
  return precise(item.startMs) + ' – ' + precise(item.endMs)
}

export function validInterval(item) {
  return (
    Number.isFinite(item.startMs) &&
    Number.isFinite(item.endMs) &&
    Math.max(0, item.startMs) < item.endMs
  )
}

export function clipBounds(item, duration) {
  if (!Number.isFinite(duration) || duration <= 0) throw new Error('无法读取视频时长，请重新加载')
  const start = Math.max(0, (item.startMs ?? 0) / 1000)
  const end = Math.min(duration, (item.endMs ?? duration * 1000) / 1000)
  if (!(start < end)) throw new Error('片段超出视频时长，请跳过或重新检索')
  return { start, end }
}

export function sameSource(a, b) {
  return a.mediaId === b.mediaId && a.version === b.version
}

// Only consolidate adjacent intervals, preserving the order of path evidence.
export function mergeQueue(items) {
  const clips = []
  for (const item of items) {
    let current = { ...item, refs: [item] }
    while (clips.length) {
      const last = clips.at(-1)
      if (
        !sameSource(last, current) ||
        current.startMs > last.endMs ||
        current.endMs < last.startMs
      )
        break
      last.startMs = Math.min(current.startMs, last.startMs)
      last.endMs = Math.max(current.endMs, last.endMs)
      last.refs.push(...current.refs)
      current = clips.pop()
    }
    clips.push(current)
  }
  return clips
}

export function validatePlayback(item, data) {
  const segments = data?.segments
  if (!data?.url || !segments?.length || !segments.every((s) => sameSource(s, item)))
    throw new Error('原片来源已变更，请刷新后重新查询')
  const byId = new Map(segments.map((s) => [s.segmentId, s]))
  for (const ref of item.refs || [item]) {
    if (!ref.segmentId && !ref.id) continue
    const segment = byId.get(ref.segmentId)
    if (
      !segment ||
      segment.id !== ref.id ||
      segment.startMs !== ref.startMs ||
      segment.endMs !== ref.endMs
    )
      throw new Error('引文已失效，请重新检索')
  }
  return data
}

// Keep each hop in server order. An unsupported edge must never become playable.
export function resolvePath(path, graph) {
  const edges = path.edgeIds.map((id) => graph.edges.find((e) => e.id === id))
  const byId = new Map(graph.evidence.map((e) => [e.id, e]))
  if (
    !edges.length ||
    edges.length > 2 ||
    edges.length !== path.evidenceIds.length ||
    !edges.every(
      (edge, i) =>
        edge?.evidenceIds.includes(path.evidenceIds[i]) && (!i || edges[i - 1].to === edge.from),
    )
  )
    return []
  const items = path.evidenceIds.map((id) => byId.get(id))
  if (items.some((e) => !e)) return []
  return items
}
