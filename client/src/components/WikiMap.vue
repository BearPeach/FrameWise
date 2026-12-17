<script setup>
import { computed, ref, shallowRef, onMounted, onBeforeUnmount, watch } from 'vue'
import {
  wikiIndex,
  wikiProjection,
  wikiPositions,
  wikiArc,
  wikiCache,
  wikiTypes,
  fitWiki,
} from './wikiLayout.js'

const props = defineProps({
  kb: { type: Number, required: true },
  nodes: { type: Array, default: () => [] },
  current: String,
  matches: { type: Array, default: null },
})
const emit = defineEmits(['select', 'read'])
const stage = ref(null)
const width = ref(730)
const height = ref(480)
const compact = computed(() => width.value < 505)
const index = computed(() => wikiIndex(props.nodes))
const mode = ref('')
const groups = shallowRef([])
const matches = computed(() => (props.matches === null ? null : new Set(props.matches)))
const focus = computed(() => (mode.value === 'near' ? props.current : null))
const pages = computed(() => {
  const data = index.value
  if (groups.value.length)
    return groups.value
      .at(-1)
      .members.map((id) => data.byId.get(id))
      .filter(Boolean)
  if (mode.value === 'near')
    return data.pages.filter(
      (p) => p.id === props.current || data.neighbors.get(props.current)?.has(p.id),
    )
  if (mode.value === 'alone') return data.isolated
  if (mode.value === 'hits') return data.pages.filter((p) => matches.value?.has(p.id))
  if (mode.value) return data.pages.filter((p) => p.type === mode.value)
  return data.pages
})
const map = computed(() => wikiProjection(index.value, pages.value, focus.value))
const all = computed(() => !mode.value && !groups.value.length)
const grouped = computed(() => map.value.items.some((p) => p.members.length > 1))
const counts = computed(() => {
  const result = { GUIDE: 0, TOPIC: 0, CONCEPT: 0, COURSE: 0 }
  for (const page of index.value.pages) result[page.type]++
  return result
})
const matchCounts = computed(
  () =>
    new Map(
      map.value.items.map((item) => [
        item.key,
        matches.value ? item.members.filter((p) => matches.value.has(p.id)).length : 0,
      ]),
    ),
)
const selected = computed(() => map.value.owner.get(props.current)?.key)
const hovered = ref(null)
const active = computed(() => hovered.value || selected.value)
const points = shallowRef(new Map())
const arcs = computed(() =>
  map.value.pairs
    .map(([a, b]) => ({
      a,
      b,
      d: wikiArc(points.value.get(a), points.value.get(b), points.value),
      hot: a === active.value || b === active.value,
    }))
    .sort((a, b) => Number(a.hot) - Number(b.hot)),
)
const camera = shallowRef({ x: 0, y: 0, scale: 1 })
const zoom = ref(1)
const moving = ref(false)
const cache = computed(() => wikiCache(props.kb, compact.value, map.value.items))
const icons = {
  GUIDE: 'M3 5Q7 3 12 6Q17 3 21 5V19Q17 17 12 20Q7 17 3 19ZM12 6V20',
  COURSE: 'M4 5H20Q22 5 22 7V17Q22 19 20 19H4Q2 19 2 17V7Q2 5 4 5ZM10 9L15 12L10 15Z',
  TOPIC: 'M2 7L12 2L22 7L12 12ZM2 12L12 17L22 12M2 17L12 22L22 17',
  CONCEPT:
    'M9 18H15M10 21H14M9 15C9 13.5 6 12 6 8.5A6 6 0 1 1 18 8.5C18 12 15 13.5 15 15M12 15V11L10 9M12 11L14 9',
}
const screenReaderHint = '单击预览，双击或按 Shift 和回车键阅读全文。连线表示页面链接。'
function radius(item) {
  if (selected.value === item.key) return 30
  if (!item.id) return 26
  return item.type === 'COURSE' ? 20 : item.type === 'CONCEPT' ? 24 : 22
}
function caption(item) {
  let result = '',
    units = 0
  const title =
    item.type === 'TOPIC' ? item.title.replace(/^从 (.+) 到 (.+)$/, '$1→$2') : item.title
  const chars = [...title]
  for (const c of chars) {
    units += c.codePointAt(0) > 255 ? 1 : 0.59
    if (units > (compact.value ? 6.5 : 8.2)) return result + '…'
    result += c
  }
  return result
}
function itemHint(item) {
  if (!item.id) return item.title + ' · ' + item.members.length + ' 页，点击展开'
  const page = item.members[0]
  return (
    wikiTypes[item.type].label +
    ' · ' +
    item.title +
    ' · ' +
    index.value.neighbors.get(item.id).size +
    ' 个相邻页面' +
    (page.summary ? '\n' + page.summary.slice(0, 110) : '')
  )
}
function faded(item) {
  if (matches.value) return !matchCounts.value.get(item.key)
  return (
    hovered.value &&
    item.key !== active.value &&
    item.key !== selected.value &&
    !map.value.adjacent.get(active.value)?.has(item.key)
  )
}
function chooseMode(next) {
  groups.value = []
  mode.value = mode.value === next ? '' : next
}
function back() {
  groups.value = groups.value.slice(0, -1)
}
function select(item, read = false) {
  if (item.id) emit(read ? 'read' : 'select', item.id)
  else if (!read)
    groups.value = [...groups.value, { title: item.title, members: item.members.map((p) => p.id) }]
}
function fit() {
  zoom.value = 1
  camera.value = fitWiki(points.value, width.value, height.value, compact.value)
}
function place(reset = false) {
  cancel()
  suppressClick = false
  hovered.value = null
  const saved = all.value && !reset ? cache.value.load() : new Map()
  points.value = wikiPositions(map.value, focus.value, compact.value, saved)
  if (all.value && points.value.size) cache.value.save(points.value)
  fit()
}
function magnify(factor, x = width.value / 2, y = height.value / 2) {
  const old = camera.value
  const next = Math.min(4, Math.max(0.45, zoom.value * factor))
  const ratio = next / zoom.value
  camera.value = {
    x: x - (x - old.x) * ratio,
    y: y - (y - old.y) * ratio,
    scale: old.scale * ratio,
  }
  zoom.value = next
}
function wheel(event) {
  if (!event.deltaY || (window.matchMedia?.('(pointer:coarse)').matches && !event.ctrlKey)) return
  event.preventDefault()
  const rect = stage.value.getBoundingClientRect()
  magnify(event.deltaY < 0 ? 1.12 : 1 / 1.12, event.clientX - rect.left, event.clientY - rect.top)
}
let drag,
  suppressClick = false
function down(event) {
  if (event.button !== 0 || drag) return
  suppressClick = false
  const key = event.target.closest('[data-wiki-key]')?.dataset.wikiKey
  drag = {
    pointer: event.pointerId,
    key,
    x: event.clientX,
    y: event.clientY,
    anchor: points.value.get(key),
    camera: camera.value,
  }
}
function move(event) {
  if (!drag || drag.pointer !== event.pointerId) return
  const dx = event.clientX - drag.x,
    dy = event.clientY - drag.y
  if (!moving.value) {
    if (Math.hypot(dx, dy) < 5) return
    stage.value.setPointerCapture?.(event.pointerId)
    moving.value = suppressClick = true
  }
  const { anchor, key, camera: origin } = drag
  if (anchor) {
    const next = new Map(points.value)
    next.set(key, { x: anchor.x + dx / origin.scale, y: anchor.y + dy / origin.scale })
    points.value = next
  } else camera.value = { ...origin, x: origin.x + dx, y: origin.y + dy }
}
function cancel() {
  drag = null
  moving.value = false
}
function up(event) {
  if (!drag || drag.pointer !== event.pointerId) return
  if (moving.value && drag.key && all.value) cache.value.save(points.value)
  cancel()
}
function click(event, item) {
  if (event.detail && suppressClick) return
  if (event.detail <= 1) select(item)
}
function leave() {
  hovered.value = null
  if (!moving.value) cancel()
}
function resize() {
  const rect = stage.value.getBoundingClientRect()
  if (!rect.width || !rect.height) return
  width.value = rect.width
  height.value = rect.height
  fit()
}
watch(
  () => props.kb,
  () => chooseMode(''),
)
watch(
  () => props.current,
  (id) => {
    if (mode.value === 'near') groups.value = []
    else if (index.value.byId.has(id) && !map.value.owner.has(id)) chooseMode('')
  },
)
watch(matches, () => {
  if (mode.value === 'hits') {
    groups.value = []
    if (!matches.value) mode.value = ''
  }
})
watch(index, () => {
  if (groups.value.length && !pages.value.length) groups.value = []
  if (wikiTypes[mode.value] && !counts.value[mode.value]) mode.value = ''
  if (mode.value === 'near' && !index.value.byId.has(props.current)) mode.value = ''
  if (mode.value === 'alone' && !index.value.isolated.length) mode.value = ''
})
watch([map, compact, () => props.kb], () => place(), { immediate: true })
let observer
onMounted(() => {
  resize()
  if (typeof ResizeObserver === 'function') {
    observer = new ResizeObserver(resize)
    observer.observe(stage.value)
  } else window.addEventListener('resize', resize)
})
onBeforeUnmount(() => {
  observer?.disconnect()
  window.removeEventListener('resize', resize)
})
</script>

<template>
  <section class="wiki-map" aria-label="Wiki 页面关系图">
    <div class="map-tools">
      <button :aria-pressed="all" @click="all ? fit() : chooseMode('')">全图</button>
      <button
        :aria-pressed="mode === 'near'"
        :disabled="!index.byId.has(current)"
        @click="chooseMode('near')"
        title="查看本页与直接相邻页面"
      >
        <svg viewBox="0 0 24 24" aria-hidden="true">
          <circle cx="12" cy="12" r="7" />
          <circle cx="12" cy="12" r="2" />
          <path d="M12 2V5M2 12H5M19 12H22M12 19V22" />
        </svg>
        聚焦当前
      </button>
      <button
        v-if="index.isolated.length"
        :aria-pressed="mode === 'alone'"
        @click="chooseMode('alone')"
      >
        孤立页 {{ index.isolated.length }}
      </button>
      <button v-if="matches" :aria-pressed="mode === 'hits'" @click="chooseMode('hits')">
        仅命中 {{ matches.size }}
      </button>
      <button v-if="groups.length" class="return" @click="back" :title="groups.at(-1).title">
        ← 上一级
      </button>
      <span v-else-if="!compact && !matches" class="helper">{{
        grouped ? '点击分组展开' : '拖动画布 · 双击阅读'
      }}</span>
    </div>
    <div
      class="map-stage"
      ref="stage"
      :class="{ moving }"
      @pointerdown="down"
      @pointermove="move"
      @pointerup="up"
      @pointercancel="up"
      @lostpointercapture="up"
      @pointerleave="leave"
      @wheel="wheel"
    >
      <div v-if="!map.items.length" class="map-empty">
        {{ mode === 'hits' ? '没有匹配的页面' : '暂无可显示的 Wiki 页面' }}
      </div>
      <svg v-else class="field" role="group" :aria-label="screenReaderHint">
        <g :transform="'translate(' + camera.x + ' ' + camera.y + ') scale(' + camera.scale + ')'">
          <path
            v-for="(edge, i) in arcs"
            :key="i"
            class="wire"
            :class="{ hot: edge.hot, muted: hovered && !edge.hot }"
            :d="edge.d"
          />
          <g
            v-for="item in map.items"
            :key="item.key"
            class="orb"
            role="button"
            tabindex="0"
            :data-wiki-key="item.key"
            :aria-label="itemHint(item)"
            :aria-pressed="selected === item.key"
            :style="{ '--tone': wikiTypes[item.type].color }"
            :class="{
              selected: selected === item.key,
              muted: faded(item),
              hit: matchCounts.get(item.key),
            }"
            :transform="'translate(' + points.get(item.key).x + ' ' + points.get(item.key).y + ')'"
            @mouseenter="!moving && (hovered = item.key)"
            @mouseleave="hovered = null"
            @focus="hovered = item.key"
            @blur="hovered = null"
            @click="click($event, item)"
            @dblclick="!suppressClick && select(item, true)"
            @keydown.enter.prevent="select(item, $event.shiftKey)"
            @keydown.space.prevent="select(item)"
          >
            <title>{{ itemHint(item) }}</title>
            <circle class="halo" :r="radius(item) + 6" />
            <circle class="core" :r="radius(item)" />
            <circle v-if="matchCounts.get(item.key)" class="ring" :r="radius(item) + 10" />
            <path
              v-if="item.id"
              class="glyph"
              :d="icons[item.type]"
              :transform="'scale(' + radius(item) / 26 + ') translate(-12 -12)'"
            />
            <text v-else class="amount" y="5">{{ item.members.length }}</text>
            <text class="label" :y="radius(item) + 22">{{ caption(item) }}</text>
          </g>
        </g>
      </svg>
    </div>
    <footer class="map-footer">
      <div class="legend" role="group" aria-label="按页面类型筛选">
        <button
          v-for="(info, type) in wikiTypes"
          :key="type"
          :disabled="!counts[type]"
          :aria-pressed="mode === type"
          :title="info.label + ' · ' + counts[type] + ' 页'"
          @click="chooseMode(type)"
        >
          <i :style="{ background: info.color }"></i>{{ info.label }}
        </button>
      </div>
      <div class="compass" role="group" aria-label="地图缩放">
        <button :disabled="zoom <= 0.45" aria-label="缩小" @click="magnify(0.8)">−</button>
        <button class="percent" title="适配当前图" @click="fit">
          {{ Math.round(zoom * 100) }}%
        </button>
        <button :disabled="zoom >= 4" aria-label="放大" @click="magnify(1.25)">＋</button>
        <button aria-label="适配画布" title="适配画布" @click="fit">
          <svg viewBox="0 0 24 24" aria-hidden="true">
            <path d="M3 9V3H9M15 3H21V9M21 15V21H15M9 21H3V15" />
          </svg>
        </button>
        <button aria-label="重置节点布局" title="重置节点布局" @click="place(true)">
          <svg viewBox="0 0 24 24" aria-hidden="true">
            <path d="M3 4V10H9M4 9A8.5 8.5 0 1 1 4 16" />
          </svg>
        </button>
      </div>
    </footer>
  </section>
</template>
<style scoped>
.wiki-map {
  position: relative;
  isolation: isolate;
  display: flex;
  flex-direction: column;
  width: 100%;
  height: 100%;
  min-height: clamp(430px, 60vh, 590px);
  min-width: 0;
  overflow: hidden;
  border: 1px solid var(--border-tech);
  border-radius: 14px;
  color: var(--text-main);
  background:
    radial-gradient(
      ellipse at center,
      color-mix(in srgb, var(--accent-soft) 60%, transparent),
      transparent 71%
    ),
    radial-gradient(color-mix(in srgb, var(--text-sub) 21%, transparent) 0.8px, transparent 1px) 0
      0/20px 20px,
    var(--bg-card);
}
.wiki-map button {
  display: inline-flex;
  justify-content: center;
  align-items: center;
  gap: 6px;
  min-height: 32px;
  padding: 5px 10px;
  font-size: 12px;
  line-height: 1.4;
  font-weight: 500;
  white-space: nowrap;
  border-radius: 7px;
  border: 1px solid transparent;
  color: var(--text-main);
  background: transparent;
  cursor: pointer;
}
.map-tools,
.legend,
.compass,
.map-footer {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
}
.map-tools {
  padding: 15px 16px 0;
}
.map-tools button {
  background: color-mix(in srgb, var(--surface-soft) 80%, transparent);
  border-color: var(--border-tech);
}
.wiki-map button:hover:not(:disabled),
.wiki-map button[aria-pressed='true'] {
  color: var(--accent);
  border-color: var(--accent-border);
  background: var(--accent-soft);
}
.wiki-map button:disabled {
  opacity: 0.43;
  cursor: not-allowed;
}
.wiki-map button svg {
  width: 16px;
  height: 16px;
}
.wiki-map button svg,
.glyph {
  stroke: currentColor;
  fill: none;
  stroke-width: 1.75;
  stroke-linecap: round;
  stroke-linejoin: round;
}
.helper {
  margin-left: auto;
  color: var(--text-sub);
  font-size: 12px;
}
.map-stage {
  position: relative;
  overflow: hidden;
  flex: 1 1 0%;
  min-height: 305px;
  cursor: grab;
  user-select: none;
  touch-action: none;
}
.map-empty {
  position: absolute;
  inset: 0;
  display: grid;
  place-items: center;
  font-size: 13px;
  color: var(--text-sub);
}
.field {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  display: block;
}
.wire {
  fill: none;
  stroke: var(--border-tech);
  stroke-width: 1.2;
  opacity: 0.55;
  vector-effect: non-scaling-stroke;
  pointer-events: none;
}
.wire.hot {
  stroke: var(--accent);
  opacity: 0.9;
  stroke-width: 1.65;
}
.wire.muted {
  opacity: 0.16;
}
.orb {
  cursor: pointer;
  color: var(--tone);
  fill: currentColor;
  text-anchor: middle;
  outline: none;
  transition: opacity 0.15s;
}
.orb.muted {
  opacity: 0.37;
}
.orb.muted:is(:hover, :focus-visible) {
  opacity: 1;
}
.orb .core {
  stroke: var(--tone);
  stroke-width: 1.5;
  fill: color-mix(in srgb, var(--tone) 13%, var(--bg-card));
  filter: drop-shadow(0 3px 4px color-mix(in srgb, var(--tone) 17%, transparent));
  transition: transform 0.15s;
}
.halo {
  fill: var(--tone);
  opacity: 0.08;
}
.orb.selected .halo {
  opacity: 0.28;
  stroke: var(--tone);
  stroke-width: 2;
  filter: drop-shadow(0 3px 4px color-mix(in srgb, var(--tone) 17%, transparent));
}
.orb.selected .core {
  fill: var(--tone);
}
.orb.selected .glyph,
.orb.selected .amount {
  color: var(--text-inverse);
  fill: currentColor;
}
.orb.selected .glyph {
  fill: none;
}
.glyph,
.amount {
  pointer-events: none;
}
.amount {
  font:
    650 15px/1.1 ui-monospace,
    monospace;
}
.ring {
  stroke: var(--tone);
  stroke-width: 1.5;
  stroke-dasharray: 3 3;
  fill: none;
}
.orb:is(:hover, :focus-visible) .core {
  transform: scale(1.1);
}
.orb:is(:hover, :focus-visible) .halo {
  opacity: 0.23;
}
.orb:focus-visible .halo {
  stroke: var(--text-main);
  stroke-width: 3;
  opacity: 0.7;
}
.label {
  fill: var(--text-main);
  font-size: 14px;
  font-weight: 550;
  stroke: var(--bg-card);
  stroke-width: 6px;
  stroke-linejoin: round;
  paint-order: stroke fill;
  pointer-events: visible;
}
.orb.selected .label,
.orb.hit .label {
  fill: var(--tone);
  font-size: 15px;
  font-weight: 700;
}
.map-stage.moving,
.moving .orb {
  cursor: grabbing;
}
.map-footer {
  justify-content: space-between;
  gap: 8px;
  padding: 0 14px 14px;
}
.legend {
  gap: 2px;
}
.legend button {
  padding: 5px 8px;
}
.legend i {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex: none;
}
.compass {
  border: 1px solid var(--border-tech);
  background: var(--bg-card);
  border-radius: 9px;
  padding: 2px;
  margin-left: auto;
  gap: 0;
}
.compass button {
  min-width: 30px;
  padding: 4px 6px;
  font-size: 16px;
}
.compass .percent {
  font-size: 12px;
  min-width: 46px;
  font-variant-numeric: tabular-nums;
}
.compass button:nth-child(4) {
  border-left-color: var(--border-tech);
  border-radius: 0;
}
@media (max-width: 780px) {
  .wiki-map {
    height: clamp(450px, 68svh, 570px);
    min-height: 0;
  }
  .map-tools,
  .map-footer {
    padding-left: 9px;
    padding-right: 9px;
  }
  .map-tools {
    padding-top: 10px;
  }
  .map-tools button,
  .legend button {
    padding: 4px 7px;
  }
  .helper {
    display: none;
  }
  .map-footer {
    align-items: center;
    justify-content: center;
    padding-bottom: 10px;
    gap: 4px;
  }
  .compass {
    margin-left: 0;
  }
  .map-stage {
    min-height: 210px;
  }
}
@media (prefers-reduced-motion: reduce) {
  .orb,
  .orb .core {
    transition: none;
  }
}
</style>
