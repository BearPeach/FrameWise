<script setup>
import {
  computed,
  nextTick,
  onBeforeUnmount,
  onMounted,
  reactive,
  ref,
  shallowRef,
  watch,
} from 'vue'
import WikiMap from './WikiMap.vue'
import BrainReplay from './BrainReplay.vue'
import { brainRequest, interval } from '../brain.js'
import { useEvidencePlayer } from '../useEvidencePlayer.js'
import { wikiIndex, wikiTypes } from './wikiLayout.js'
import { followUpScope, wikiMarkdown, wikiRuns, wikiSources } from './wikiArticle.js'
import './wiki.css'

const props = defineProps({ library: { type: Object, required: true }, view: String })
const emit = defineEmits(['view', 'add', 'ask', 'index', 'context', 'replay'])
const active = computed(() => ['map', 'docs'].includes(props.view))
const docs = computed(() => props.view === 'docs')
const base = props.library.id + '/wiki/'
const graph = shallowRef(null)
const article = shallowRef(null)
const current = ref('index')
const loading = ref(false)
const err = ref('')
const message = ref('')
const history = ref([])
const forward = ref([])
const reader = ref(null)
const canvas = ref(null)
const rail = ref(null)
const search = ref(null)
const term = ref('')
const matches = shallowRef(null)
const results = ref(false)
const searching = ref(false)
const searchError = ref('')
const modal = ref(null)
const folded = ref({})
const drawer = ref(false)
const groups = { GUIDE: '全库导览', TOPIC: '跨课专题', CONCEPT: '概念词条', COURSE: '课程笔记' }
const nodes = computed(() => graph.value?.nodes || [])
watch(nodes, (items) => emit('index', items))
const index = computed(() => wikiIndex(nodes.value))
const lookup = (id) => index.value.byId.get(id)
const edgeCount = computed(
  () => [...index.value.neighbors.values()].reduce((sum, set) => sum + set.size, 0) / 2,
)
const page = computed(() => article.value?.page)
const selected = computed(() => lookup(current.value))
const sources = computed(() => wikiSources(page.value))
const hits = computed(() => [...sources.value.values()].map((x) => x.evidence))
const direct = computed(() =>
  [...sources.value.values()].filter((c) => c.role === 'DIRECT').map((c) => c.evidence),
)
const scope = computed(() => followUpScope(props.library, sources.value, false))
const quote = ref('')
function captureSelection() {
  if (!active.value || !page.value || !scope.value.ids) return
  const range = window.getSelection()
  const inside = [reader.value, rail.value].some(
    (el) => el && el.contains(range?.anchorNode) && el.contains(range?.focusNode),
  )
  quote.value = inside ? range.toString().trim().slice(0, 160) : ''
}
const origin = computed(() => {
  const current = page.value
  if (!current || !scope.value.ids) return null
  if (quote.value)
    return { ids: scope.value.ids, title: quote.value, type: 'SELECTION', hint: quote.value }
  if (current.type === 'GUIDE') return null
  return {
    ids: scope.value.ids,
    title: current.title,
    type: current.type,
    hint: current.type === 'COURSE' ? '' : current.title.slice(0, 160),
  }
})
watch(origin, (source) => emit('context', source))
const tree = computed(() =>
  Object.entries(groups)
    .map(([type, label]) => ({
      type,
      label,
      items: nodes.value
        .filter((n) => n.type === type)
        .sort((a, b) => a.title.localeCompare(b.title, 'zh-CN', { numeric: true })),
    }))
    .filter((g) => g.items.length),
)
const links = computed(() =>
  [
    { label: '引用此页', ids: article.value?.backlinks || [] },
    { label: '正文链接', ids: selected.value?.links || [] },
  ].filter((group) => group.ids.length),
)
const blocks = computed(() =>
  docs.value
    ? (page.value?.blocks || []).map((block) => {
        const runs = wikiRuns(block, index.value.byId)
        const embedded = new Set(runs.map((run) => run.id))
        return {
          ...block,
          runs,
          more: block.links.filter((id) => !embedded.has(id)),
          refs: [...new Set(block.citations.map((c) => c.evidence.id))].map((id) =>
            sources.value.get(id),
          ),
        }
      })
    : [],
)
const fingerprint = (lib) =>
  JSON.stringify([
    lib.name,
    lib.members.map((m) => [m.mediaId, m.title, m.version, m.textStatus, m.graphStatus]),
  ])

let graphReq, articleReq, searchReq, timer
const player = reactive(
  useEvidencePlayer(
    (item, signal) => {
      const { mediaId, version, segmentId } = item
      const refs = item.refs?.map((e) => e.segmentId)
      // A scrub to a different line on the same timeline is a normal single-media request.
      if (!sources.value.has(item.id))
        return brainRequest(
          props.library.id + '/play',
          { mediaIds: [mediaId], mediaId, version, segmentId, refs },
          signal,
        )
      return brainRequest(
        base + 'pages/' + current.value + '/play',
        { fingerprint: article.value.version, mediaId, version, segmentId, refs },
        signal,
      )
    },
    (item) => hits.value.some((s) => s.mediaId === item.mediaId && s.version === item.version),
  ),
)
function closeReplay() {
  player.clear()
  modal.value?.close()
}
function play(items) {
  if (!items.length) return
  player.clear()
  emit('replay')
  if (!modal.value.open) modal.value.showModal()
  modal.value.scrollTop = 0
  player.add(items, true)
  if (player.clips.length) void player.jump(0)
}
function resetPage() {
  articleReq?.abort()
  loading.value = false
  closeReplay()
  article.value = null
  quote.value = ''
  if (reader.value) reader.value.scrollTop = 0
  if (rail.value) rail.value.scrollTop = 0
}
async function reload(clear = false, retry = true) {
  graphReq?.abort()
  const req = (graphReq = new AbortController())
  if (clear) {
    matches.value = null
    searchReq?.abort()
    graph.value = null
    resetPage()
    err.value = ''
  }
  try {
    const next = await brainRequest(base + 'graph', null, req.signal)
    if (req.signal.aborted) return
    if (graph.value?.version === next.version && article.value && !err.value) return
    graph.value = next
    err.value = ''
    if (!lookup(current.value)) {
      message.value = '原页面的来源已失效，已返回全库导览。'
      current.value = 'index'
    }
    for (const stack of [history, forward]) stack.value = stack.value.filter((id) => lookup(id))
    if (term.value.trim()) find()
    await loadArticle(retry)
  } catch (e) {
    if (!req.signal.aborted) {
      resetPage()
      matches.value = null
      searchReq?.abort()
      graph.value = null
      err.value = e.message || '无法加载 Wiki'
    }
  }
}
async function loadArticle(retry = true) {
  resetPage()
  if (!selected.value) return
  const req = (articleReq = new AbortController())
  loading.value = true
  err.value = ''
  try {
    const result = await brainRequest(base + 'pages/' + current.value, null, req.signal)
    if (req.signal.aborted) return
    if (result.version !== graph.value.version || result.page.id !== current.value)
      throw new Error('知识库已更新，请刷新')
    article.value = result
  } catch (e) {
    if (req.signal.aborted) return
    if (retry) return reload(false, false)
    err.value = e.message || '页面加载失败'
  } finally {
    if (!req.signal.aborted) loading.value = false
  }
}
function navigate(id, read = false, track = true) {
  if (!lookup(id)) return
  results.value = drawer.value = false
  message.value = ''
  if (term.value) term.value = ''
  folded.value[lookup(id).type] = false
  if (current.value !== id) {
    if (track) {
      history.value.push(current.value)
      forward.value = []
    }
    current.value = id
    void loadArticle()
  }
  if (read) emit('view', 'docs')
  if (rail.value?.closest('.vb-primary-view')?.clientWidth <= 850)
    nextTick(() => (read || docs.value ? reader : rail).value?.scrollIntoView?.({ block: 'start' }))
}
function step(back) {
  const [from, to] = back ? [history, forward] : [forward, history]
  if (!from.value.length) return
  to.value.push(current.value)
  navigate(from.value.pop(), false, false)
}
function showInMap() {
  emit('view', 'map')
  nextTick(() => canvas.value?.scrollIntoView?.({ block: 'nearest' }))
}
function find(openFirst = false) {
  clearTimeout(timer)
  searchReq?.abort()
  matches.value = null
  searchError.value = ''
  const q = term.value.trim()
  searching.value = !!q
  if (!q) {
    results.value = false
    return
  }
  const req = (searchReq = new AbortController())
  timer = setTimeout(
    async () => {
      try {
        const ids = await brainRequest(base + 'search?q=' + encodeURIComponent(q), null, req.signal)
        if (!req.signal.aborted) {
          matches.value = ids.filter((id) => lookup(id))
          if (openFirst && matches.value.length && results.value) navigate(matches.value[0])
        }
      } catch (e) {
        if (!req.signal.aborted) searchError.value = e.message || '搜索失败'
      } finally {
        if (!req.signal.aborted) searching.value = false
      }
    },
    openFirst ? 0 : 180,
  )
}
function chooseFirst(event) {
  if (event.isComposing) return
  if (matches.value?.length) navigate(matches.value[0])
  else if (term.value.trim()) {
    results.value = true
    find(true)
  }
}
function ask() {
  if (!scope.value.ids) return
  captureSelection()
  const current = origin.value || {
    ids: scope.value.ids,
    title: page.value.title,
    type: page.value.type,
    hint: '',
  }
  emit('ask', current)
  if (quote.value) window.getSelection()?.removeAllRanges()
}
function askClip() {
  const s =
    player.playback?.segments.find(
      (s) => s.startMs <= player.position * 1000 && s.endMs > player.position * 1000,
    ) || player.selected
  if (!s) return
  const hint = (s.transcript || s.ocrTexts?.join(' ') || s.refs?.[0]?.title || '').slice(0, 160)
  const source = {
    ids: [s.mediaId],
    title: interval(s) + ' · ' + (hint || s.title),
    hint,
    type: 'CLIP',
  }
  closeReplay()
  emit('ask', source)
}
function download() {
  const md = wikiMarkdown(page.value, index.value.byId, article.value.backlinks)
  const a = document.createElement('a')
  const url = URL.createObjectURL(new Blob([md], { type: 'text/markdown;charset=utf-8' }))
  a.href = url
  a.download = page.value.title.slice(0, 90).replace(/[\\/:*?"<>|]/g, '_') + '.md'
  a.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
function keys(e) {
  if (!active.value || modal.value?.open || document.querySelector('dialog[open]')) return
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault()
    search.value?.focus()
    search.value?.select()
  }
  if (e.key === 'Escape') results.value = drawer.value = false
}
watch(term, () => {
  results.value = !!term.value.trim()
  find()
})
watch(
  () => props.view,
  () => {
    quote.value = ''
    results.value = drawer.value = false
    if (!active.value) closeReplay()
    else if (!loading.value) void reload()
  },
)
watch(
  () => props.library,
  (next, old) => {
    if (!active.value && !graph.value) return
    const changed = fingerprint(old) !== fingerprint(next)
    if (changed || active.value) void reload(changed)
  },
)
onMounted(() => {
  document.addEventListener('selectionchange', captureSelection)
  window.addEventListener('keydown', keys)
  void reload()
})
onBeforeUnmount(() => {
  document.removeEventListener('selectionchange', captureSelection)
  window.removeEventListener('keydown', keys)
  graphReq?.abort()
  articleReq?.abort()
  searchReq?.abort()
  clearTimeout(timer)
  closeReplay()
})
</script>
<template>
  <section class="vw" aria-label="全库 Wiki">
    <div class="vw-bar vb-row">
      <div class="vw-info vb-row">
        <strong>{{ docs ? '文档目录' : '全库 Wiki 图' }}</strong>
        <span v-if="graph">{{ nodes.length }} 篇页面 <i>·</i> {{ edgeCount }} 组链接</span>
        <button class="vb-link" title="刷新 Wiki" aria-label="刷新 Wiki" @click="reload()">
          <svg viewBox="0 0 24 24"><path d="M21 10a9 9 0 1 0-2 8M21 4v6h-6" /></svg>
        </button>
      </div>
      <div
        class="vw-find"
        @focusout="!$event.currentTarget.contains($event.relatedTarget) && (results = false)"
      >
        <svg viewBox="0 0 24 24">
          <circle cx="10" cy="10" r="7" />
          <path d="m15 15 6 6" />
        </svg>
        <input
          ref="search"
          type="search"
          aria-label="搜索 Wiki"
          v-model="term"
          maxlength="120"
          placeholder="搜索标题、别名、正文"
          @focus="results = !!term.trim()"
          @keydown.enter.prevent="chooseFirst"
        />
        <kbd v-if="!term">Ctrl K</kbd>
        <div v-if="results" class="vw-results">
          <p v-if="searching">查找中…</p>
          <p v-else-if="searchError">{{ searchError }}</p>
          <p v-else-if="!matches?.length">没有匹配的页面</p>
          <button v-for="id in matches" :key="id" @mousedown.prevent @click="navigate(id)">
            <span :style="{ color: wikiTypes[lookup(id).type].color }">{{
              wikiTypes[lookup(id).type].label
            }}</span>
            <strong>{{ lookup(id).title }}</strong>
            <small>{{ lookup(id).summary }}</small>
          </button>
        </div>
      </div>
    </div>
    <div v-if="err" role="alert" class="vb-warn">
      {{ err }} <button @click="reload(true)">重试</button>
    </div>
    <div v-else-if="!graph" role="status" class="vb-panel vb-empty">正在整理全库页面与出处…</div>
    <div v-else-if="!library.members.length" class="vb-panel vb-empty">
      <h2>为「{{ library.name }}」添加第一门课</h2>
      <p>视频完成索引后，这里会自动生成课程笔记、概念词条和它们之间的链接。</p>
      <button class="vb-primary" @click="emit('add')">从视频资料库添加</button>
    </div>
    <template v-else>
      <p v-if="message" role="status" class="vb-warn">{{ message }}</p>
      <div class="vw-grid" :class="{ 'vw-docs': docs }">
        <div v-show="!docs" ref="canvas" class="vw-canvas">
          <WikiMap
            :kb="library.id"
            :nodes="nodes"
            :current="current"
            :matches="matches"
            @select="navigate"
            @read="navigate($event, true)"
          />
        </div>
        <aside
          v-if="docs"
          class="vw-tree vw-pane"
          :class="{ 'vw-expanded': drawer }"
          aria-label="文档目录"
        >
          <button class="vw-toggle" :aria-expanded="drawer" @click="drawer = !drawer">
            文档目录 · {{ nodes.length }} 篇 <span>{{ drawer ? '收起' : '展开' }}</span>
          </button>
          <div v-for="group in tree" :key="group.type" class="vw-folder">
            <button
              :aria-expanded="!folded[group.type]"
              @click="folded[group.type] = !folded[group.type]"
            >
              <svg
                viewBox="0 0 24 24"
                :style="{ transform: folded[group.type] ? 'rotate(-90deg)' : '' }"
              >
                <path d="m6 9 6 6 6-6" />
              </svg>
              {{ group.label }}<small>{{ group.items.length }}</small>
            </button>
            <template v-if="!folded[group.type]">
              <button
                v-for="n in group.items"
                :key="n.id"
                :aria-current="n.id === current ? 'page' : null"
                class="vw-tree-node"
                :style="{ '--category': wikiTypes[n.type].color }"
                @click="navigate(n.id)"
              >
                <i></i>{{ n.title }}
              </button>
            </template>
          </div>
        </aside>
        <article v-if="docs" ref="reader" class="vw-reader vw-pane" aria-label="Wiki 正文">
          <div class="vw-topline">
            <button
              class="vw-arrow"
              aria-label="上一篇访问的文档"
              :disabled="!history.length"
              @click="step(true)"
            >
              ←
            </button>
            <button
              class="vw-arrow"
              aria-label="下一篇访问的文档"
              :disabled="!forward.length"
              @click="step(false)"
            >
              →
            </button>
            <span class="vb-grow"></span>
            <span class="vw-ask">
              <button
                :disabled="!!scope.error"
                :title="scope.error || '根据当前文档的来源提问'"
                @mousedown.prevent
                @click="ask"
              >
                {{ quote ? '引用选文提问' : '基于本页提问' }}
              </button>
            </span>
            <button @click="showInMap">在图中查看</button>
            <button
              @click="download"
              :disabled="!page"
              title="导出 Markdown"
              aria-label="导出 Markdown"
            >
              <svg viewBox="0 0 24 24"><path d="M12 3v12m-5-5 5 5 5-5M4 16v5h16v-5" /></svg>
              Markdown
            </button>
          </div>
          <div v-if="page" class="vw-copy">
            <span class="vw-type" :style="{ '--category': wikiTypes[page.type].color }">{{
              wikiTypes[page.type].label
            }}</span>
            <h2>{{ page.title }}</h2>
            <p class="vw-intro">{{ page.summary }}</p>
            <section v-for="(block, i) of blocks" :key="i">
              <h3>{{ block.heading }}</h3>
              <p class="vw-prose">
                <template v-for="(run, k) in block.runs" :key="k"
                  ><button v-if="run.id" @click="navigate(run.id)" class="vw-inline">
                    {{ run.text }}</button
                  ><template v-else>{{ run.text }}</template></template
                ><button
                  v-for="c in block.refs"
                  :key="c.evidence.id"
                  class="vw-cite"
                  :title="c.evidence.title + ' · ' + interval(c.evidence)"
                  :aria-label="'回放引文 ' + c.number"
                  @click="play([c.evidence])"
                >
                  {{ c.number }}
                </button>
              </p>
              <div class="vw-tags" v-if="block.more.length">
                <button v-for="id in block.more" :key="id" @click="navigate(id)">
                  {{ lookup(id).title }}
                </button>
              </div>
            </section>
          </div>
          <p v-else class="vb-empty">正在读取正文…</p>
        </article>
        <aside
          ref="rail"
          class="vw-rail vw-pane"
          :aria-label="docs ? '原片与相关页面' : '词条预览'"
        >
          <template v-if="!docs && selected">
            <div class="vw-topline">
              <button
                class="vw-arrow"
                aria-label="上一个访问的页面"
                :disabled="!history.length"
                @click="step(true)"
              >
                ←
              </button>
              <button
                class="vw-arrow"
                aria-label="下一个访问的页面"
                :disabled="!forward.length"
                @click="step(false)"
              >
                →
              </button>
              <span class="vw-type" :style="{ '--category': wikiTypes[selected.type].color }">{{
                wikiTypes[selected.type].label
              }}</span>
              <button class="vb-link vb-end" @click="navigate(current, true)">阅读全文 ↗</button>
            </div>
            <h2>{{ selected.title }}</h2>
            <p class="vw-intro">{{ selected.summary }}</p>
          </template>
          <p v-if="loading" role="status" class="vb-caption">正在核对出处…</p>
          <template v-if="page">
            <section v-if="!docs" class="vw-section vw-ask">
              <button :disabled="!!scope.error" @mousedown.prevent @click="ask">
                {{ quote ? '引用选文提问' : '基于本页提问' }}
              </button>
              <small>{{ scope.error || scope.ids.length + ' 门来源课程' }}</small>
            </section>
            <section v-if="sources.size" class="vw-section vw-sources">
              <div class="vw-topline">
                <h3>
                  原片证据 <small>{{ sources.size }}</small>
                </h3>
                <button v-if="sources.size > 1" class="vb-link vb-end" @click="play(hits)">
                  顺序回放 ▷
                </button>
              </div>
              <button
                v-if="direct.length && direct.length < hits.length"
                class="vb-link vw-proof"
                @click="play(direct)"
              >
                只播放直接依据 · {{ direct.length }} 段
              </button>
              <button
                v-for="{ evidence: e, role, number } in sources.values()"
                :key="e.id"
                class="vw-reference"
                :aria-label="'回放 ' + e.title + ' ' + interval(e)"
                @click="play([e])"
              >
                <span class="vw-source-title"
                  ><i>{{ number }}</i
                  ><strong>{{ e.title }}</strong
                  ><svg viewBox="0 0 24 24"><path d="M7 4v16l13-8Z" /></svg
                ></span>
                <span class="vw-quote">{{ e.quote }}</span>
                <small
                  ><span>{{ interval(e) }}</span> · {{ e.source === 'OCR' ? '画面' : '语音' }} ·
                  <em :class="{ direct: role === 'DIRECT' }">{{
                    role === 'DIRECT' ? '直接依据' : '仅提及'
                  }}</em></small
                >
              </button>
            </section>
            <section v-for="group in links" :key="group.label" class="vw-section">
              <h3>
                {{ group.label }} <small>{{ group.ids.length }}</small>
              </h3>
              <div class="vw-tags">
                <button
                  v-for="id in group.ids"
                  :key="id"
                  :style="{ '--category': wikiTypes[lookup(id).type].color }"
                  @click="navigate(id)"
                >
                  <i></i>{{ lookup(id).title }}
                </button>
              </div>
            </section>
          </template>
        </aside>
      </div>
    </template>
    <dialog
      ref="modal"
      class="vb-panel vw-modal"
      aria-label="Wiki 原片回放"
      @close="player.clear()"
    >
      <div class="vw-topline">
        <strong>{{ page?.title }} · 原片回放</strong
        ><button v-if="player.playback" class="vb-end" @click="askClip">问这段视频</button
        ><button @click="closeReplay">关闭回放 ×</button>
      </div>
      <BrainReplay :controller="player" :hits="hits" @open="player.open($event)" />
      <div class="vw-tags" v-if="player.clips.length">
        <button
          v-for="(clip, i) in player.clips"
          :key="clip.id"
          :aria-pressed="player.index === i"
          @click="player.jump(i)"
        >
          {{ i + 1 }} · {{ clip.title }}　{{ interval(clip) }}
        </button>
      </div>
      <p v-if="player.queueNotice" class="vb-caption">{{ player.queueNotice }}</p>
    </dialog>
  </section>
</template>
