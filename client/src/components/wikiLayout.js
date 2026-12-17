// Wiki links are navigational. Keep a single undirected edge even if both pages link back.
export const wikiTypes = {
  GUIDE: { label: '导览', color: 'var(--guide)' },
  TOPIC: { label: '专题', color: 'var(--topic)' },
  CONCEPT: { label: '概念', color: 'var(--concept)' },
  COURSE: { label: '课程', color: 'var(--course)' },
}

function order(a, b) {
  return a.id < b.id ? -1 : a.id > b.id ? 1 : 0
}

export function wikiIndex(nodes) {
  const byId = new Map(nodes.map((p) => [p.id, p]))
  const pages = [...byId.values()].sort(order)
  const neighbors = new Map(pages.map((p) => [p.id, new Set()]))
  for (const page of pages) {
    for (const other of page.links || []) {
      if (other === page.id || !neighbors.has(other)) continue
      neighbors.get(page.id).add(other)
      neighbors.get(other).add(page.id)
    }
  }
  return { byId, pages, neighbors, isolated: pages.filter((p) => neighbors.get(p.id).size === 0) }
}

// A group is a navigation affordance, never a real page id. Partition related pages
// by type and shared topic, then split oversized buckets until all leaves are reachable.
export const MAX_ITEMS = 18
export function wikiProjection(index, pages, focus) {
  const { neighbors, byId } = index
  const items = []
  const owner = new Map()
  function single(page) {
    const item = {
      id: page.id,
      key: 'page:' + page.id,
      type: page.type,
      title: page.title,
      members: [page],
    }
    items.push(item)
    owner.set(page.id, item)
  }
  if (pages.length <= MAX_ITEMS) pages.forEach(single)
  else {
    const buckets = new Map(Object.keys(wikiTypes).map((type) => [type, []]))
    const anchor = new Map()
    for (const page of pages) {
      if (page.id === focus || page.id === 'index') {
        single(page)
        continue
      }
      const related = [...neighbors.get(page.id)].map((id) => byId.get(id))
      const topic =
        related.filter((p) => p.type === 'TOPIC').sort(order)[0] ||
        related.filter((p) => p.type === 'COURSE').sort(order)[0]
      anchor.set(page.id, topic)
      buckets.get(page.type)?.push(page)
    }
    // Four types, at most two pinned pages and twelve full groups.
    const size = Math.max(3, Math.ceil(pages.length / (MAX_ITEMS - buckets.size - 2)))
    for (const [type, bucket] of buckets) {
      bucket.sort((a, b) => order(anchor.get(a) || a, anchor.get(b) || b) || order(a, b))
      for (let i = 0; i < bucket.length; i += size) {
        const members = bucket.slice(i, i + size)
        if (members.length === 1) {
          single(members[0])
          continue
        }
        const topic = anchor.get(members[0].id)
        const common = topic && members.every((p) => anchor.get(p.id)?.id === topic.id)
        const title = common
          ? (bucket.length > size ? i / size + 1 + ' · ' : '') +
            topic.title +
            ' · ' +
            wikiTypes[type].label
          : wikiTypes[type].label + ' ' + (i + 1) + '–' + (i + members.length)
        const item = { key: 'group:' + type + ':' + i, title, type, members }
        items.push(item)
        members.forEach((p) => owner.set(p.id, item))
      }
    }
  }
  const adjacent = new Map(items.map((p) => [p.key, new Set()]))
  const pairs = []
  for (const page of pages) {
    const a = owner.get(page.id)
    for (const other of neighbors.get(page.id)) {
      const b = owner.get(other)
      if (!a || !b || a === b || adjacent.get(a.key).has(b.key)) continue
      pairs.push([a.key, b.key])
      adjacent.get(a.key).add(b.key)
      adjacent.get(b.key).add(a.key)
    }
  }
  return { items, pairs, owner, adjacent }
}

function rowSlots(count, compact) {
  const cols = Math.ceil(Math.sqrt(count * (compact ? 0.68 : 1.22)))
  const rows = Math.ceil(count / cols)
  const stepX = compact ? 122 : 142
  const stepY = compact ? 102 : 111
  const slots = []
  for (let r = 0; r < rows; r++) {
    const size = Math.ceil((count - slots.length) / (rows - r))
    for (let c = 0; c < size; c++) {
      slots.push({
        x: (c - (size - 1) / 2) * stepX,
        y: (r - (rows - 1) / 2) * stepY + (compact ? 0 : c % 2 ? 7 : -7),
      })
    }
  }
  return slots
}

function orbitSlots(count, compact) {
  if (count === 1) return [{ x: 0, y: 0 }]
  if (count === 2)
    return [
      { x: compact ? -76 : -128, y: -27 },
      { x: compact ? 76 : 128, y: 27 },
    ]
  if (count === 3)
    return [
      { x: 0, y: -81 },
      { x: compact ? -78 : -154, y: 81 },
      { x: compact ? 78 : 154, y: 81 },
    ]
  const countOuter = count - 1
  const slots = [{ x: 0, y: 0 }]
  const rx = compact ? (count <= 5 ? 116 : 135) : count <= 5 ? 198 : 246
  const ry = compact ? (count <= 5 ? 122 : 155) : count <= 5 ? 136 : 157
  for (let i = 0; i < countOuter; i++) {
    const angle = -Math.PI / 2 + ((i - (countOuter % 2 ? 0.5 : 0)) * 2 * Math.PI) / countOuter
    slots.push({ x: Math.round(Math.cos(angle) * rx), y: Math.round(Math.sin(angle) * ry) })
  }
  return slots
}

const space = (a, b) => Math.hypot(a.x - b.x, a.y - b.y)
const priority = { GUIDE: 0, TOPIC: 1, CONCEPT: 2, COURSE: 3 }
// Anchor the most connected concept, not the user's latest click, so previewing
// different documents doesn't move the graph. Cached coordinates also survive minor edits.
export function wikiPositions(projected, focus, compact, cached = new Map()) {
  const { items, adjacent } = projected
  const points = new Map()
  if (!items.length) return points
  const slots =
    items.length <= 9 ? orbitSlots(items.length, compact) : rowSlots(items.length, compact)
  const degree = (p) => adjacent.get(p.key).size
  const center =
    items.find((p) => p.id === focus) ||
    [...items].sort(
      (a, b) =>
        Number(b.type === 'CONCEPT') - Number(a.type === 'CONCEPT') ||
        degree(b) - degree(a) ||
        order({ id: a.key }, { id: b.key }),
    )[0]
  const ordered = items
    .filter((p) => p !== center)
    .sort(
      (a, b) =>
        priority[a.type] - priority[b.type] ||
        degree(b) - degree(a) ||
        order({ id: a.key }, { id: b.key }),
    )
  const targets = new Map()
  function take(page, cost) {
    const best = slots.reduce((a, b) => (cost(a) <= cost(b) ? a : b))
    slots.splice(slots.indexOf(best), 1)
    targets.set(page.key, best)
  }
  take(center, (p) => space(p, { x: 0, y: 0 }))
  for (const page of ordered) {
    const bias = page.type === 'GUIDE' ? -0.15 : page.type === 'TOPIC' ? 0.15 : 0
    const direction = page.type === 'COURSE' ? 1 : page.type === 'CONCEPT' ? 0 : -1
    take(page, (p) => Math.abs(p.y - direction * 215) - p.x * bias)
  }
  const retained = items.filter((p) => cached.has(p.key))
  if (
    retained.length === items.length ||
    (retained.length >= items.length * 0.65 && items.length >= 4)
  ) {
    for (const page of retained) points.set(page.key, cached.get(page.key))
  }
  // The base slots already account for captions. Only resolve collisions when
  // inserting new pages among retained positions from a previous revision.
  if (!points.size) return targets
  for (const [key, point] of targets) {
    if (points.has(key)) continue
    const available = (p) =>
      [...points.values()].every(
        (v) => Math.abs(p.x - v.x) >= (compact ? 113 : 131) || Math.abs(p.y - v.y) >= 98,
      )
    let next = point
    if (!available(next)) {
      next = [...targets.values()]
        .filter(available)
        .sort((a, b) => space(a, point) - space(b, point))[0]
      if (!next) {
        next = { ...point }
        while (!available(next)) next = { x: next.x, y: next.y + 109 }
      }
    }
    points.set(key, next)
  }
  return points
}

export function fitWiki(points, width, height, compact) {
  const coords = [...points.values()]
  if (!coords.length) return { x: width / 2, y: height / 2, scale: 1 }
  const xs = coords.map((p) => p.x),
    ys = coords.map((p) => p.y)
  const left = Math.min(...xs),
    right = Math.max(...xs),
    top = Math.min(...ys),
    bottom = Math.max(...ys)
  const scale = Math.min(
    1.12,
    width / (right - left + (compact ? 124 : 156)),
    height / (bottom - top + 123),
  )
  return {
    x: width / 2 - (scale * (left + right)) / 2,
    y: height / 2 - scale * ((top + bottom) / 2 + 12),
    scale,
  }
}

// Choose a gentle arc that avoids cutting through another node or its caption.
export function wikiArc(from, to, points) {
  const dx = to.x - from.x,
    dy = to.y - from.y
  let best,
    minimum = Infinity
  for (const bend of [0.06, -0.09, 0.19, -0.22, 0.31, -0.34]) {
    const x = (from.x + to.x) / 2 - dy * bend
    const y = (from.y + to.y) / 2 + dx * bend
    let cost = Math.abs(bend) * 16
    for (const p of points.values()) {
      if (p === from || p === to) continue
      const t = Math.max(
        0,
        Math.min(1, ((p.x - from.x) * dx + (p.y - from.y) * dy) / (dx * dx + dy * dy || 1)),
      )
      const px = from.x + t * dx - 2 * t * (1 - t) * dy * bend
      const py = from.y + t * dy + 2 * t * (1 - t) * dx * bend
      cost += Math.max(0, 46 - Math.hypot(p.x - px, p.y + 8 - py))
    }
    if (cost < minimum) {
      best = 'M' + from.x + ' ' + from.y + ' Q' + x + ' ' + y + ' ' + to.x + ' ' + to.y
      minimum = cost
      if (cost <= 1) break
    }
  }
  return best
}

// Store no titles, document text, raw page identifiers or media URLs.
function fingerprint(key) {
  let hash = 2166136261
  for (let i = 0; i < key.length; i++) hash = Math.imul(hash ^ key.charCodeAt(i), 16777619)
  return (hash >>> 0).toString(36)
}
export function wikiCache(kb, compact, items) {
  const key = 'videobrain:wiki-layout:v1:' + kb + ':' + (compact ? 'portrait' : 'wide')
  const ids = new Map(items.map((p) => [p.key, fingerprint(p.key)]))
  return {
    load() {
      const result = new Map()
      try {
        const saved = JSON.parse(localStorage.getItem(key) || '{}')
        for (const [id, name] of ids) {
          const point = saved[name]
          if (point && [point.x, point.y].every((v) => Number.isFinite(v) && Math.abs(v) <= 1e5))
            result.set(id, point)
        }
      } catch {
        /* Private browsing or invalidated storage. */
      }
      return result
    },
    save(points) {
      try {
        const record = {}
        for (const [id, point] of points)
          if (ids.has(id)) record[ids.get(id)] = { x: point.x, y: point.y }
        localStorage.setItem(key, JSON.stringify(record))
      } catch {
        /* Layout still works with storage disabled. */
      }
    },
  }
}
