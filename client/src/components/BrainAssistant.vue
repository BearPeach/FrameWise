<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { interval } from '../brain.js'
import BrainReplay from './BrainReplay.vue'
import AssistantTurn from './AssistantTurn.vue'
import { useAssistant } from './useAssistant.js'
import './assistant.css'

const props = defineProps({ library: Object, nodes: Array, page: Object })
const emit = defineEmits(['manage'])
const view = defineModel('view')
const width = defineModel('width')
const {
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
} = useAssistant(props)
const spark =
  'M10 3c.9 6 2 8 8 9-6 1-7 3-8 9-1-6-2-8-8-9 6-1 7-3 8-9ZM19 1c.4 2.6 1.2 3.6 4 4-2.8.4-3.6 1.4-4 4-.4-2.6-1.2-3.6-4-4 2.8-.4 3.6-1.4 4-4Z'
const viewport = ref(window.innerWidth)
const visible = computed(() => view.value !== 'closed')
const full = computed(() => view.value === 'full')
const narrow = computed(() => viewport.value < 1040)
const modal = computed(() => visible.value && (full.value || narrow.value))
const wide = computed(() => full.value && viewport.value >= 940)
const maxWidth = computed(() => Math.max(370, Math.min(680, viewport.value - 620)))
const panelWidth = computed(
  () => width.value || Math.round(Math.max(390, Math.min(480, viewport.value * 0.34))),
)
const dragging = ref(false)
const settings = ref(false)
const showScope = ref(false)
const expanded = computed(() => wide.value || showScope.value)
const adjusted = computed(
  () =>
    (!agent.value && (mode.value !== 'AUTO' || generate.value)) || rerank.value || compare.value,
)
const panel = ref(null)
const trigger = ref(null)
const input = ref(null)
const feed = ref(null)
const preview = ref(null)
const hasMedia = computed(() => !!(p.clips.length || p.selected))
const segment = computed(() =>
  p.playback?.segments.find(
    (s) =>
      s.startMs <= p.position * 1000 &&
      s.endMs > p.position * 1000 &&
      (s.transcript || s.ocrTexts?.length),
  ),
)
let previousFocus
function focus() {
  nextTick(() =>
    ((playback.value && !wide.value) || !availableCourses.value.length
      ? panel
      : input
    ).value?.focus({ preventScroll: true }),
  )
}
function show(source) {
  if (!visible.value) {
    previousFocus = document.activeElement
    view.value = 'dock'
  }
  if (
    source ||
    props.page?.type === 'SELECTION' ||
    (!pinned.value && !turns.value.length && !query.value && !hasMedia.value)
  ) {
    followPage(source || props.page)
    showScope.value = blocked.value
    back()
  }
  focus()
}
function fresh() {
  reset()
  followPage(props.page)
  showScope.value = blocked.value
  settings.value = false
  focus()
}
function close() {
  p.pause()
  view.value = 'closed'
  nextTick(() =>
    (previousFocus?.isConnected && previousFocus !== document.body
      ? previousFocus
      : trigger.value
    )?.focus({ preventScroll: true }),
  )
}
function toggleFull() {
  view.value = full.value ? 'dock' : 'full'
  showScope.value = false
  focus()
}
function manage() {
  close()
  emit('manage')
}
function edit(prompt) {
  query.value = prompt
  focus()
}
function showMedia() {
  playback.value = true
  showScope.value = false
}
function askSegment() {
  const s = segment.value
  if (!s) return
  const hint = (s.transcript || s.ocrTexts.join(' ')).slice(0, 160)
  choose(selected.value, {
    title: interval(s) + ' · ' + hint,
    hint,
    type: 'CLIP',
    ids: selected.value,
  })
  back()
  focus()
}
async function send(browse) {
  if (busy.value || blocked.value || (!browse && disabled.value)) return
  showScope.value = settings.value = false
  const pending = submit(browse)
  const current = turns.value.at(-1)
  await nextTick()
  const log = feed.value
  if (log) log.scrollTop = log.scrollHeight
  const top = log?.scrollTop
  focus()
  await pending
  await nextTick()
  // Reveal the beginning of the reply without interrupting someone reading older turns.
  if (log && visible.value && current === turns.value.at(-1) && Math.abs(log.scrollTop - top) < 3) {
    const last = log.querySelector('.va-turn:last-child')
    if (last) log.scrollTop += last.getBoundingClientRect().top - log.getBoundingClientRect().top
  }
}
function enter(event) {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing && event.keyCode !== 229) {
    event.preventDefault()
    send(false)
  }
}
function keys(event) {
  if (
    !visible.value ||
    event.defaultPrevented ||
    event.isComposing ||
    document.querySelector('dialog[open]')
  )
    return
  if (event.key === 'Escape') {
    if (settings.value) settings.value = false
    else if (showScope.value && !wide.value) showScope.value = false
    else if (full.value) toggleFull()
    else close()
    event.preventDefault()
  } else if (modal.value && (event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k') {
    event.stopImmediatePropagation()
    event.preventDefault()
    focus()
  }
}
function changeWidth(w) {
  width.value = Math.min(maxWidth.value, Math.max(370, w))
}
function beginResize(event) {
  event.currentTarget.setPointerCapture(event.pointerId)
  dragging.value = true
}
function resize(event) {
  if (dragging.value) changeWidth(window.innerWidth - event.clientX)
}
function updateViewport() {
  viewport.value = window.innerWidth
  if (width.value) changeWidth(width.value)
}
watch(playback, (on) => {
  if (on) showScope.value = false
})
watch(
  () => p.revision,
  () => {
    if (preview.value) preview.value.scrollTop = 0
  },
)
watch(blocked, (v) => {
  if (v) showScope.value = true
})
watch(modal, (on, _previous, cleanup) => {
  if (!on) return
  const elements = [
    document.querySelector('.vb-primary-view'),
    document.querySelector('.navbar'),
  ].filter((el) => el && !el.inert)
  const scroll = document.documentElement.style.overflow
  elements.forEach((el) => {
    el.inert = true
  })
  document.documentElement.style.overflow = 'hidden'
  cleanup(() => {
    elements.forEach((el) => {
      el.inert = false
    })
    document.documentElement.style.overflow = scroll
  })
})
onMounted(() => {
  window.addEventListener('resize', updateViewport)
  window.addEventListener('keydown', keys, true)
})
onBeforeUnmount(() => {
  window.removeEventListener('resize', updateViewport)
  window.removeEventListener('keydown', keys, true)
})
defineExpose({ show, pause: p.pause })
</script>

<template>
  <button
    v-if="!visible"
    class="va-launch"
    ref="trigger"
    @mousedown.prevent
    @click="show()"
    aria-label="问问 AI"
  >
    <svg viewBox="0 0 24 24"><path :d="spark" /></svg>问问 AI<span v-if="busy"> ···</span>
  </button>
  <div v-if="visible && modal && !full" class="va-shade" @click="close"></div>
  <aside
    v-show="visible"
    class="va-panel"
    ref="panel"
    :class="{ 'va-full': full, 'va-wide': wide, 'va-media': hasMedia && playback }"
    :role="modal ? 'dialog' : 'complementary'"
    :aria-modal="modal || undefined"
    aria-label="知识库 AI 助手"
    tabindex="-1"
  >
    <div
      v-if="!full && !narrow"
      class="va-resize"
      role="separator"
      aria-label="调整助手宽度"
      aria-orientation="vertical"
      tabindex="0"
      :aria-valuenow="panelWidth"
      :aria-valuemax="maxWidth"
      aria-valuemin="370"
      @pointerdown="beginResize"
      @pointermove="resize"
      @lostpointercapture="dragging = false"
      @keydown.left.prevent="changeWidth(panelWidth + 20)"
      @keydown.right.prevent="changeWidth(panelWidth - 20)"
    ></div>
    <header class="va-top vb-row">
      <svg viewBox="0 0 24 24" class="va-star"><path :d="spark" /></svg>
      <h3 class="vb-grow">AI 助手</h3>
      <button class="va-icon" aria-label="新对话" title="新对话" @click="fresh">
        <svg viewBox="0 0 24 24">
          <path
            d="M14 5H5a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-8M17 4l3 3M9 15l1-4 9-9 3 3-9 9Z"
          />
        </svg>
      </button>
      <button
        class="va-icon"
        :aria-label="full ? '退出全屏' : '全屏问答'"
        :title="full ? '返回侧栏' : '全屏问答'"
        @click="toggleFull"
      >
        <svg viewBox="0 0 24 24">
          <path
            :d="
              full ? 'M3 8h5V3m8 0v5h5m0 8h-5v5M8 21v-5H3' : 'M3 9V3h6m6 0h6v6m0 6v6h-6m-6 0H3v-6'
            "
          />
        </svg>
      </button>
      <button class="va-icon" aria-label="收起助手" title="收起助手" @click="close">
        <svg viewBox="0 0 24 24"><path d="m6 6 12 12M18 6 6 18" /></svg>
      </button>
    </header>
    <div class="va-body">
      <div class="va-tools">
        <h3 v-if="wide" class="va-library">{{ library.name }}</h3>
        <section class="vb-scope" :class="{ 'va-expanded': expanded }" aria-label="本次问答范围">
          <div class="vb-row">
            <button
              class="vb-scope-toggle"
              :aria-expanded="expanded"
              :disabled="wide"
              @click="showScope = !showScope"
            >
              <svg viewBox="0 0 24 24">
                <path d="m3 7 9-4 9 4-9 4zM3 12l9 4 9-4M3 17l9 4 9-4" />
              </svg>
              问答范围 <strong :title="scopeLabel">{{ scopeLabel }}</strong>
              <svg v-if="!wide" class="vb-chevron" viewBox="0 0 24 24">
                <path d="m6 9 6 6 6-6" />
              </svg>
            </button>
            <div class="vb-row vb-end vb-choose" v-if="expanded">
              <button
                class="vb-link"
                :disabled="
                  selected.length >= 100 ||
                  !visibleCourses.some((m) => !selected.includes(m.mediaId))
                "
                @click="selectAll"
              >
                {{
                  scopeFilter.trim()
                    ? '选中匹配项'
                    : availableCourses.length > 100
                      ? '选至 100 门'
                      : '全选'
                }}
              </button>
              <button class="vb-link" v-if="selected.length" @click="choose([])">清空选择</button>
            </div>
          </div>
          <template v-if="expanded">
            <input
              v-if="availableCourses.length > 6"
              v-model="scopeFilter"
              class="vb-filter-course"
              type="search"
              aria-label="筛选可提问的课程"
              placeholder="筛选可提问的课程"
            />
            <div class="vb-chips">
              <div
                v-for="m in visibleCourses"
                :key="m.mediaId"
                class="vb-member"
                :class="{ 'vb-checked': selected.includes(m.mediaId) }"
              >
                <label :title="m.title">
                  <input
                    type="checkbox"
                    :checked="selected.includes(m.mediaId)"
                    @change="toggle(m.mediaId)"
                    :value="m.mediaId"
                    :disabled="selected.length >= 100 && !selected.includes(m.mediaId)"
                  />
                  <span>{{ m.title }}</span>
                </label>
                <button
                  v-if="selected.includes(m.mediaId)"
                  class="vb-preview"
                  :title="'播放原片 ' + m.title"
                  :aria-label="'播放原片 ' + m.title"
                  @click="open(m)"
                >
                  <svg viewBox="0 0 24 24"><path d="M7 4v16l13-8Z" /></svg>
                </button>
              </div>
              <small v-if="!visibleCourses.length">没有匹配的课程</small>
            </div>
            <p v-if="availableCourses.length < members.length" class="vb-caption">
              {{ members.length - availableCourses.length }} 门课暂不可检索
              <button class="vb-link" @click="manage">查看课程状态 →</button>
            </p>
            <p v-if="availableCourses.length > 100" class="vb-caption">本次最多选择 100 门课。</p>
            <p v-if="p.queue.length" class="vb-caption">更换课程会清空回放队列。</p>
          </template>
        </section>

        <div v-if="hasMedia && !wide" class="va-back vb-row">
          <button class="vb-link" @click="playback ? back() : showMedia()">
            {{
              playback
                ? '← 返回对话'
                : p.clips.length
                  ? '回放队列 · ' + p.clips.length + ' 段 →'
                  : '返回时间轴 →'
            }}
          </button>
          <small v-if="p.queueNotice && !playback" role="status">{{ p.queueNotice }}</small>
        </div>
        <div class="va-preview" v-show="wide || playback" ref="preview">
          <BrainReplay v-show="p.selected" :controller="p" :hits="hits" @open="open" />
          <button v-if="segment" class="vb-link" @click="askSegment">引用当前字幕提问 ↗</button>
          <aside v-if="p.clips.length" class="vb-panel vb-queue">
            <div class="vb-row">
              <h3 class="vb-grow">回放队列</h3>
              <small>{{ p.clips.length }} 段 · {{ p.queue.length }} 条引文</small>
            </div>
            <div class="vb-row">
              <button class="vb-primary vb-grow" :disabled="!!blocked" @click="start(0)">
                {{ p.index >= 0 ? '从头连播' : '连续播放' }}
              </button>
              <button @click="p.clearQueue()">清空</button>
            </div>
            <p role="status" class="vb-caption" v-if="p.queueNotice">{{ p.queueNotice }}</p>
            <div class="vb-scroll">
              <article
                class="vb-clip"
                v-for="(clip, i) in p.clips"
                :key="clip.id"
                :class="{ 'vb-checked': i === p.index }"
              >
                <div class="vb-row">
                  <button class="vb-link vb-grow" @click="start(i)">
                    {{ i + 1 }} · {{ clip.title }}
                  </button>
                  <button :aria-label="'移除第 ' + (i + 1) + ' 段'" @click="p.remove(i)">×</button>
                </div>
                <small class="vb-clock">{{ interval(clip) }} · {{ clip.refs.length }} 条</small>
                <div class="vb-row">
                  <button v-for="(s, j) in clip.refs" :key="s.id" class="vb-link" @click="open(s)">
                    引文 {{ j + 1 }}
                    {{ interval(s) }}
                  </button>
                </div>
              </article>
            </div>
          </aside>

          <p class="vb-caption" v-if="wide && !hasMedia">
            点击课程旁的播放键或回答中的引文，查看原片与字幕时间轴。
          </p>
        </div>
      </div>
      <div class="va-chat" v-show="wide || !playback || !hasMedia">
        <div class="va-scroll" ref="feed" role="log" aria-label="对话记录">
          <div class="va-column">
            <p v-if="notice" class="vb-warn" role="status">{{ notice }}</p>
            <div v-if="!availableCourses.length" class="vb-empty">
              <h3>{{ members.length ? '课程正在准备中' : '还没有可用课程' }}</h3>
              <p>课程的文本索引就绪后，就可以提问了。</p>
              <button @click="manage">前往课程管理</button>
            </div>
            <div v-else-if="!turns.length" class="va-welcome">
              <svg viewBox="0 0 24 24" class="va-star"><path :d="spark" /></svg>
              <h2>
                {{
                  context?.type === 'CONCEPT'
                    ? '想了解 ' + context.title + ' 的哪一部分？'
                    : '想从视频里了解什么？'
                }}
              </h2>
              <p>
                {{
                  blocked
                    ? '请先选择本次提问的课程。'
                    : agent
                      ? '适合跨课比较和复杂问题。我会拆解问题，按需多轮查证，再给出带引文的回答。'
                      : '快速查找课程原话和知识点，点击引文即可回看原片。'
                }}
              </p>
              <button v-for="example in examples" :key="example" @click="edit(example)">
                {{ example }} <span>↗</span>
              </button>
            </div>
            <AssistantTurn
              v-for="turn in turns"
              :key="turn.id"
              :turn="turn"
              :drafting="query.length > 0"
              :queued="queued"
              :busy="busy"
              :active="scopeKey === turn.scope"
              @open="open"
              @add="p.add"
              @path="p.add($event, true)"
              @restore="restore"
              @edit="edit"
            />
          </div>
        </div>
        <footer class="va-bottom">
          <div class="va-column">
            <p v-if="p.queueNotice && !p.clips.length" role="status" class="vb-warn">
              {{ p.queueNotice }}
            </p>
            <div v-if="context" class="va-context vb-row">
              <span class="vb-grow" :title="context.hint || context.title"
                >{{
                  context.type === 'CLIP'
                    ? '字幕'
                    : context.type === 'SINGLE'
                      ? '单课'
                      : context.type === 'SELECTION'
                        ? '选文'
                        : 'Wiki'
                }}
                · {{ context.title }}</span
              >
              <button
                class="va-icon"
                aria-label="移除上下文"
                title="移除上下文，保留所选课程"
                @click="choose(selected)"
              >
                ×
              </button>
            </div>
            <div class="va-switch vb-row">
              <div class="va-modes" role="group" aria-label="回答模式">
                <button
                  :disabled="busy"
                  :aria-pressed="!agent"
                  @click="agent = false"
                  title="按检索规则快速查找原文"
                >
                  <svg viewBox="0 0 24 24"><path d="M14 2 4 14h7l-1 8 10-12h-7z" /></svg>快速问答
                </button>
                <button
                  :disabled="busy"
                  :aria-pressed="agent"
                  @click="agent = true"
                  title="由模型拆解问题、调用工具并核验引文"
                >
                  <svg viewBox="0 0 24 24"><path :d="spark" /></svg>深度思考
                </button>
              </div>
              <button
                class="vb-link"
                :disabled="busy || blocked"
                @click="send(true)"
                title="可输入概念，留空浏览已选课程的关系"
              >
                查图
              </button>
              <button
                class="vb-link vb-end"
                :aria-expanded="settings"
                @click="settings = !settings"
              >
                检索设置{{ adjusted ? ' ·' : '' }} {{ settings ? '⌃' : '⌄' }}
              </button>
            </div>
            <div v-if="settings" class="va-settings">
              <div class="vb-row">
                <select v-if="!agent" aria-label="检索模式" v-model="mode">
                  <option value="AUTO">自动检索</option>
                  <option value="HYBRID">混合检索</option>
                  <option value="TEXT">仅关键词</option>
                  <option value="VECTOR">仅向量</option>
                  <option value="GRAPH">图谱增强</option>
                </select>
                <label
                  ><input type="checkbox" v-model="rerank" />{{
                    !agent && mode === 'TEXT' ? '本地重排' : 'BGE 语义重排'
                  }}</label
                >
                <label><input type="checkbox" v-model="compare" />比较课程</label>
                <label v-if="!agent"
                  ><input type="checkbox" v-model="generate" />AI 证据评估与摘要</label
                >
              </div>
              <p class="vb-caption" v-if="agent">
                模型按需选择关键词、向量、混合检索、查图、读取片段和扩展上下文。每次提问最多调用模型
                6 次（含独立核验）、工具 6 次，证据不足时可改写问题并补检一次。
              </p>
              <p class="vb-caption" v-else>
                仅关键词模式使用本地检索与排序。向量检索可能调用外部服务。
              </p>
            </div>
            <p v-if="rerank && (agent || mode !== 'TEXT')" class="vb-caption va-cost">
              语义重排会将问题和候选原文发送给重排服务，可能产生费用。
            </p>
            <p v-if="!agent && generate" class="vb-caption va-cost">
              模型会判断证据能否回答问题，核对摘要并标明缺口。每问最多调用两次对话模型，发送问题和相关原文，可能计费。
            </p>
            <p v-if="compare" class="vb-caption">
              {{
                sources.length < 2
                  ? '请至少勾选两门课程进行比较。'
                  : '比较所选 ' + sources.length + ' 门课'
              }}
            </p>
            <form @submit.prevent="send(false)" class="va-compose">
              <textarea
                ref="input"
                v-model="query"
                rows="2"
                maxlength="500"
                aria-label="向 AI 助手提问"
                :disabled="!availableCourses.length"
                @keydown="enter"
                :placeholder="
                  blocked
                    ? '请先选择课程'
                    : turns.length
                      ? '继续追问，或提出新问题…'
                      : '输入问题，Shift + Enter 换行'
                "
              ></textarea>
              <button
                v-if="busy"
                type="button"
                class="vb-primary"
                aria-label="停止等待回答"
                @click="stop"
              >
                ■
              </button>
              <button
                v-else
                type="submit"
                class="vb-primary"
                :disabled="disabled"
                aria-label="发送问题"
              >
                <svg viewBox="0 0 24 24"><path d="M12 20V4m-7 7 7-7 7 7" /></svg>
              </button>
            </form>
            <small v-if="agent" class="va-footnote va-cost">
              问题、上下文和原文将交给模型查证，可能产生费用。每问最多 6 次对话模型请求和 6
              次工具调用。
            </small>
            <small v-else class="va-footnote">
              {{ generate ? 'AI 证据评估与摘要已开启' : '基于课程原文回答 · 模型摘要关闭' }}
            </small>
          </div>
        </footer>
      </div>
    </div>
  </aside>
</template>
