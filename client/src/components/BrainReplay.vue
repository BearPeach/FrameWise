<script setup>
import { computed, ref, watch, nextTick } from 'vue'
import { formatEvidenceTime as time, interval, sameSource } from '../brain.js'
const props = defineProps({ controller: Object, hits: Array })
const p = props.controller
const emit = defineEmits(['open'])
const transcript = ref(null)
const follow = ref(true)
const segments = computed(() => p.playback?.segments || [])
const active = computed(
  () =>
    segments.value
      .filter((s) => s.startMs <= p.position * 1000 && s.endMs > p.position * 1000)
      .sort(
        (a, b) =>
          Number(b.id === p.selected?.id) - Number(a.id === p.selected?.id) ||
          Number(!!b.transcript) - Number(!!a.transcript) ||
          b.startMs - a.startMs,
      )[0],
)
const marked = computed(() => new Set(props.hits.map((s) => s.id)))
const marks = computed(() => [
  ...new Map(
    props.hits.filter((s) => p.selected && sameSource(s, p.selected)).map((s) => [s.id, s]),
  ).values(),
])
function attach(el) {
  p.player = el
}
async function center() {
  await nextTick()
  const list = transcript.value
  const current = list?.querySelector('.vb-now')
  if (current) list.scrollTop = current.offsetTop - (list.clientHeight - current.clientHeight) / 2
}
watch(active, () => {
  if (follow.value) center()
})
watch(follow, (on) => {
  if (on) center()
})
watch(
  () => p.revision,
  () => {
    follow.value = true
  },
)
function percent(ms) {
  return Math.min(100, Math.max(0, ms / (p.duration * 10))) + '%'
}
const focused = computed(
  () =>
    p.selected &&
    segments.value.find((s) => sameSource(s, p.selected) && s.segmentId === p.selected.segmentId),
)
const citationSource = computed(() => {
  const refs = p.selected?.refs || [p.selected]
  const types = [...new Set(refs.map((item) => item?.source).filter(Boolean))]
  return (types.join(' + ') || focused.value?.source || '').replace('VISION', '画面推断')
})
</script>
<template>
  <div class="vb-replay">
    <div v-if="!p.selected" class="vb-empty">
      <h3>选择一段原片</h3>
      <p>点击课程旁的「原片」浏览完整转写，或从引文定位到对应区间。</p>
    </div>
    <template v-else>
      <div class="vb-row vb-video-title">
        <h3 class="vb-grow">{{ p.selected.title }}</h3>
        <span v-if="p.index >= 0" class="vb-badge"
          >连播 {{ p.index + 1 }} / {{ p.clips.length }}</span
        >
      </div>
      <div class="vb-screen">
        <video
          v-if="p.playback"
          :key="p.revision"
          :ref="attach"
          :src="p.playback.url"
          playsinline
          controls
          preload="metadata"
          @loadedmetadata="p.ready"
          @timeupdate="p.update"
          @ended="p.update"
          @play="p.onPlay"
          @pause="p.onPause"
          @error="p.onError"
        ></video>
        <div v-if="p.busy" role="status" class="vb-center">正在核对来源并加载原片…</div>
        <div v-if="p.error" role="alert" class="vb-empty">
          <p class="vb-warn">{{ p.error }}</p>
          <button @click="p.open(p.selected, p.index)">重试</button>
          <button v-if="p.index >= 0 && p.index + 1 < p.clips.length" @click="p.jump(p.index + 1)">
            跳过
          </button>
        </div>
      </div>
      <div class="vb-row vb-transport">
        <button v-if="p.index >= 0" :disabled="!p.index" @click="p.jump(p.index - 1)">
          上一段
        </button>
        <button
          v-if="!p.error"
          class="vb-primary"
          :disabled="p.busy"
          @click="p.playing ? p.pause() : p.resume()"
        >
          {{ p.playing ? '暂停' : '播放' }}
        </button>
        <button
          v-if="p.index >= 0"
          :disabled="p.index + 1 >= p.clips.length"
          @click="p.jump(p.index + 1)"
        >
          下一段
        </button>
        <button v-if="p.index >= 0" @click="p.exit()">退出连播</button>
        <span v-if="p.duration" class="vb-clock"
          >{{ time(p.position * 1000) }} / {{ time(p.duration * 1000) }}</span
        >
      </div>
      <p v-if="p.notice" role="status" class="vb-warn">{{ p.notice }}</p>
      <div v-if="p.duration" class="vb-timeline">
        <div class="vb-track">
          <button
            v-for="s in marks"
            :key="s.id"
            :style="{
              left: percent(s.startMs),
              width: percent(Math.min(s.endMs, p.duration * 1000) - s.startMs),
            }"
            :title="interval(s)"
            :aria-label="'定位 ' + interval(s)"
            @click="emit('open', s)"
          ></button>
          <i :style="{ left: percent(p.position * 1000) }"></i>
        </div>
        <div class="vb-row">
          <h3 class="vb-grow">字幕时间轴</h3>
          <small
            >{{ p.playback?.partial ? '附近及选中' : '共' }} {{ segments.length }} 段 ·
            {{ marks.length }} 处引文</small
          >
          <button
            v-if="p.playback?.partial"
            class="vb-link"
            :disabled="p.expanding"
            @click="p.fullTranscript()"
          >
            {{ p.expanding ? '加载中…' : '展开完整时间轴' }}
          </button>
          <label><input type="checkbox" v-model="follow" /> 跟随播放</label>
        </div>
        <p v-if="p.expansionError" role="alert" class="vb-warn">{{ p.expansionError }}</p>
        <p v-if="focused" class="vb-caption">
          定位区间 {{ interval(p.selected) }} · {{ citationSource }}
        </p>
        <div
          ref="transcript"
          class="vb-transcript"
          @wheel.passive="follow = false"
          @touchmove.passive="follow = false"
        >
          <div v-for="(s, i) in segments" :key="s.id">
            <small v-if="!i || s.chunkId !== segments[i - 1].chunkId" class="vb-chunk"
              >知识片段 · {{ time(s.startMs) }}</small
            >
            <div class="vb-line" :class="{ 'vb-now': s === active, 'vb-marked': marked.has(s.id) }">
              <button class="vb-line-main" @click="emit('open', s)">
                <span class="vb-clock"
                  >{{ time(s.startMs) }} <small v-if="marked.has(s.id)">引文</small></span
                >
                <span
                  >{{
                    s.source === 'VISION'
                      ? '画面推断 · ' + s.quote
                      : s.transcript || (!s.ocrTexts?.length ? '该区间无转写' : '')
                  }}<small v-if="s.ocrTexts?.length"
                    >画面 · {{ s.ocrTexts.join(' / ') }}</small
                  ></span
                >
              </button>
              <button
                class="vb-link"
                :title="'加入队列 ' + interval(s)"
                :aria-label="'加入队列 ' + interval(s)"
                @click="p.add([s])"
              >
                ＋
              </button>
            </div>
          </div>
        </div>
      </div>
    </template>
  </div>
</template>
