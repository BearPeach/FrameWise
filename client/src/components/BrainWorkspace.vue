<script setup>
import { computed, ref, shallowRef, onMounted, onBeforeUnmount, nextTick } from 'vue'
import BrainAssistant from './BrainAssistant.vue'
import BrainCourses from './BrainCourses.vue'
import WikiWorkspace from './WikiWorkspace.vue'
import { brainRequest } from '../brain.js'
import './brain.css'

defineProps({ videos: Array, loading: Boolean, hasMore: Boolean, listError: String })
const filter = defineModel('filter')
const emit = defineEmits(['fetch', 'upload'])
const libraries = shallowRef([])
const kb = ref(null)
const library = computed(() => libraries.value.find((x) => x.id === kb.value))
const members = computed(() => library.value?.members || [])
const branches = ['textStatus', 'vectorStatus', 'graphStatus']
const assistant = ref(null)
const assistantView = ref('closed')
const assistantWidth = ref(null)
const offset = ref(85)
const page = shallowRef(null)
let navbarObserver
const wikiNodes = shallowRef([])
const catalogError = ref('')
const updating = ref(false)
const initial = ref(true)
const dialog = ref(null)
const action = ref('')
const target = ref(null)
const picks = ref([])
const name = ref('')
const dialogError = ref('')
const dialogTitle = {
  create: '新建知识库',
  rename: '重命名知识库',
  add: '添加已有视频',
  remove: '移出课程',
  delete: '删除知识库',
}
const area = ref('map')
const inWiki = computed(() => ['map', 'docs'].includes(area.value))
const managing = computed(() => area.value === 'members')
let refreshRequest, refreshTimer
const lifetime = new AbortController()
function switchLibrary(id) {
  assistantView.value = 'closed'
  area.value = 'map'
  kb.value = id
  wikiNodes.value = []
  page.value = null
}
function askCourse(course) {
  assistant.value.show({ ids: [course.mediaId], title: course.title, type: 'SINGLE', hint: '' })
}
function addFromEmptyWiki() {
  area.value = 'members'
  manage('add')
}
async function refresh(preferred) {
  clearTimeout(refreshTimer)
  refreshRequest?.abort()
  const request = (refreshRequest = new AbortController())
  try {
    const data = await brainRequest('libraries', null, request.signal)
    if (request.signal.aborted) return
    if (preferred === undefined) preferred = kb.value
    libraries.value = data
    if (!data.some((l) => l.id === preferred)) preferred = data[0]?.id ?? null
    if (preferred !== kb.value) switchLibrary(preferred)
    catalogError.value = ''
  } catch (e) {
    if (!request.signal.aborted) catalogError.value = e.message || '加载失败，请刷新'
  } finally {
    if (!request.signal.aborted) {
      initial.value = false
      const pending = members.value.some((m) =>
        branches.some((k) => ['RUNNING', 'PENDING'].includes(m[k])),
      )
      refreshTimer = setTimeout(sync, pending && !catalogError.value ? 5000 : 30000)
    }
  }
}
function sync() {
  clearTimeout(refreshTimer)
  if (!updating.value && !document.hidden && !dialog.value?.open) void refresh()
  else refreshTimer = setTimeout(sync, 5000)
}
function manage(kind, member = null) {
  refreshRequest?.abort()
  clearTimeout(refreshTimer)
  refreshTimer = setTimeout(sync, 5000)
  action.value = kind
  target.value = member
  name.value = kind === 'rename' ? library.value.name : ''
  picks.value = []
  dialogError.value = ''
  dialog.value.showModal()
  nextTick(() => dialog.value.querySelector('input')?.focus())
}
async function save(kind = action.value, member = target.value) {
  if (updating.value) return
  updating.value = true
  clearTimeout(refreshTimer)
  refreshRequest?.abort()
  dialogError.value = catalogError.value = ''
  const id = kb.value
  let active = id
  const added = kind === 'add' ? [...picks.value] : []
  const signal = lifetime.signal
  try {
    if (kind === 'create')
      active = (await brainRequest('libraries', { name: name.value.trim() }, signal)).id
    if (kind === 'rename') await brainRequest(id + '/rename', { name: name.value.trim() }, signal)
    if (kind === 'add') await brainRequest(id + '/members', { mediaIds: added }, signal)
    if (kind === 'remove')
      await brainRequest(id + '/members/' + member.mediaId, null, signal, 'DELETE')
    if (kind === 'delete') await brainRequest(id, null, signal, 'DELETE')
    if (kind === 'retry') await brainRequest(id + '/retry/' + member.mediaId, {}, signal)
    if (signal.aborted) return
    if (kind === 'delete' || kind === 'create') switchLibrary(kind === 'delete' ? null : active)
    dialog.value.close()
    await refresh(active)
  } catch (e) {
    if (signal.aborted) return
    if (kind === 'retry') catalogError.value = e.message
    else dialogError.value = e.message
    refreshTimer = setTimeout(sync, 5000)
  } finally {
    updating.value = false
  }
}
onMounted(() => {
  const bar = document.querySelector('.navbar')
  if (bar && window.ResizeObserver) {
    navbarObserver = new window.ResizeObserver(() => {
      offset.value = bar.offsetHeight
    })
    navbarObserver.observe(bar)
  }
  void refresh()
  window.addEventListener('focus', sync)
})
onBeforeUnmount(() => {
  lifetime.abort()
  refreshRequest?.abort()
  navbarObserver?.disconnect()
  clearTimeout(refreshTimer)
  window.removeEventListener('focus', sync)
})
</script>
<template>
  <main
    class="vb"
    :class="{ 'vb-docked': assistantView === 'dock' }"
    :style="{
      '--va-width': assistantWidth ? assistantWidth + 'px' : undefined,
      '--va-offset': offset + 'px',
    }"
  >
    <div class="vb-primary-view">
      <header class="vb-heading vb-row">
        <div class="vb-grow">
          <h1>视频知识库</h1>
        </div>
        <select
          v-if="library"
          aria-label="当前知识库"
          :value="kb"
          :disabled="updating"
          @change="switchLibrary(Number($event.target.value))"
        >
          <option v-for="l in libraries" :key="l.id" :value="l.id">
            {{ l.name }} · {{ l.members.length }} 门课
          </option>
        </select>
        <button :disabled="updating" @click="manage('create')">＋ 新建库</button>
        <button v-if="library && managing" :disabled="updating" @click="manage('rename')">
          改名
        </button>
        <button v-if="library && managing" :disabled="updating" @click="manage('delete')">
          删除库
        </button>
      </header>
      <p v-if="catalogError" role="alert" class="vb-warn">
        {{ catalogError }} <button @click="refresh()">刷新</button>
      </p>
      <div v-if="initial" class="vb-empty">正在加载知识库…</div>
      <div v-else-if="!library && !catalogError" class="vb-empty vb-panel">
        <h2>创建你的第一个视频知识库</h2>
        <p>从资料库添加课程，跨视频查找原话、探索概念关系，再连续回看证据。</p>
        <button class="vb-primary" @click="manage('create')">新建知识库</button>
        <button @click="emit('upload')">去上传视频</button>
      </div>
      <nav v-if="library" class="vb-row vb-tabs vb-sections" aria-label="知识库视图">
        <button
          v-for="(label, key) in {
            map: 'Wiki 图谱',
            docs: 'Wiki 文档',
            members: '课程管理',
          }"
          :key="key"
          :aria-pressed="area === key"
          @click="area = key"
        >
          {{ label }}
        </button>
      </nav>
      <WikiWorkspace
        v-if="library"
        v-show="inWiki"
        :key="kb"
        :library="library"
        :view="area"
        @view="area = $event"
        @ask="assistant.show($event)"
        @context="page = $event"
        @replay="assistant.pause()"
        @index="wikiNodes = $event"
        @add="addFromEmptyWiki"
      />
      <BrainCourses
        v-if="library && managing"
        :key="kb"
        :members="members"
        :updating="updating"
        @refresh="refresh()"
        @add="manage('add')"
        @remove="manage('remove', $event)"
        @retry="save('retry', $event)"
        @ask="askCourse"
      />
    </div>
    <BrainAssistant
      v-if="library"
      :key="'assistant-' + kb"
      ref="assistant"
      :library="library"
      :nodes="wikiNodes"
      :page="inWiki ? page : null"
      v-model:view="assistantView"
      v-model:width="assistantWidth"
      @manage="area = 'members'"
    />
    <dialog
      ref="dialog"
      class="vb-panel"
      aria-labelledby="vb-dialog-title"
      @cancel="updating && $event.preventDefault()"
    >
      <form @submit.prevent="save()">
        <h2 id="vb-dialog-title">{{ dialogTitle[action] }}</h2>
        <input
          v-if="action === 'create' || action === 'rename'"
          v-model="name"
          aria-label="知识库名称"
          required
          maxlength="80"
          placeholder="知识库名称"
        />
        <template v-if="action === 'add'">
          <p class="vb-caption">
            新课程按需调用转写和向量服务。若已开启画面理解，还会发送抽样关键帧。这些服务可能计费，已有索引将复用。
          </p>
          <input
            type="search"
            v-model="filter"
            aria-label="搜索已有视频"
            placeholder="搜索视频名称"
            @keydown.enter.prevent
          />
          <div class="vb-picker vb-scroll">
            <label v-for="v in videos" :key="v.id">
              <input
                type="checkbox"
                v-model="picks"
                :value="v.id"
                :disabled="
                  v.status !== 'COMPLETED' ||
                  members.some((m) => m.mediaId === v.id) ||
                  (!picks.includes(v.id) && picks.length >= 100)
                "
              />{{ v.filename }}
              <small v-if="members.some((m) => m.mediaId === v.id)">已添加</small>
              <small v-else-if="v.status !== 'COMPLETED'">不可用</small>
            </label>
            <p v-if="loading">正在读取资料库…</p>
            <button v-else-if="listError" type="button" @click="emit('fetch', {})">
              {{ listError }} · 重试
            </button>
            <button v-else-if="hasMore" type="button" @click="emit('fetch', { more: true })">
              加载更多
            </button>
            <button v-else-if="!videos.length" type="button" @click="emit('upload')">
              没有匹配的视频 · 去上传
            </button>
          </div>
        </template>
        <p v-if="action === 'remove'">
          从当前库移出「{{ target?.title }}」？原片和其他库不受影响。
        </p>
        <p v-if="action === 'delete'">
          确认删除「{{ library?.name }}」？库内关联将被清除，保留原片和其他库。
        </p>
        <p role="alert" class="vb-warn" v-if="dialogError">{{ dialogError }}</p>
        <div class="vb-row">
          <button type="button" class="vb-end" :disabled="updating" @click="dialog.close()">
            取消
          </button>
          <button
            class="vb-primary"
            :disabled="
              updating ||
              (action === 'add' && !picks.length) ||
              (['create', 'rename'].includes(action) && !name.trim())
            "
          >
            {{ updating ? '保存中…' : action === 'add' ? '添加 ' + picks.length + ' 门' : '确认' }}
          </button>
        </div>
      </form>
    </dialog>
  </main>
</template>
