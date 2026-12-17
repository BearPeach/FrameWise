<script setup>
// Development-only browser test. The application build has no route to this page.
import { reactive, ref, watch, onBeforeUnmount } from 'vue'
import BrainReplay from './components/BrainReplay.vue'
import { useEvidencePlayer } from './useEvidencePlayer.js'
import a from '../../test-fixtures/videobrain/A-Semaphore.mp4?url'
import b from '../../test-fixtures/videobrain/B-AQS.mp4?url'
import './components/brain.css'

const clips = [
  [1, 1000, 4000],
  [1, 3000, 6000],
  [2, 1000, 4000],
].map(([mediaId, startMs, endMs], i) => ({
  mediaId,
  title: mediaId === 1 ? 'A · Semaphore' : 'B · AQS',
  version: 'fixture',
  segmentId: String(i),
  id: String(i),
  chunkId: String(mediaId),
  source: 'OCR',
  startMs,
  endMs,
  transcript: '测试区间 ' + (i + 1),
  ocrTexts: [],
}))
const player = reactive(
  useEvidencePlayer(
    async ({ mediaId }) => ({
      url: mediaId === 1 ? a : b,
      segments: clips.filter((e) => e.mediaId === mediaId),
    }),
    (e) => clips.some((s) => s.id === e.id),
  ),
)
const samples = ref([])
function record(type, video) {
  const item = player.selected
  const target = type === '定位' ? item.startMs : item.endMs
  const actual = Math.round(video.currentTime * 1000)
  samples.value.push({ title: item.title, type, target, actual, delta: actual - target })
}
watch(
  () => player.player,
  (video) => {
    if (!video) return
    video.muted = true
    video.addEventListener(
      'seeked',
      () => {
        if (player.player === video) record('定位', video)
      },
      { once: true },
    )
  },
  { flush: 'sync' },
)
// Capture the playhead before replacing the element or resetting it to the requested end.
watch(
  () => player.playing,
  (now, before) => {
    if (!now && before && player.index >= 0 && player.player) record('暂停', player.player)
  },
  { flush: 'sync' },
)
function run() {
  player.clear()
  samples.value = []
  player.add(clips)
  player.jump(0)
}
onBeforeUnmount(player.clear)
</script>

<template>
  <article class="vb">
    <h1>区间回放测试</h1>
    <p>
      三条引文应合并为两段。A 播放 1 至 6 秒，B 播放 1 至 4 秒。保持页面可见，测试期间请勿手动切换。
    </p>
    <button class="vb-primary" @click="run">开始测量</button>
    <p>{{ player.queue.length }} 条引文 · {{ player.clips.length }} 个区间</p>
    <table>
      <thead>
        <tr>
          <th>样片</th>
          <th>事件</th>
          <th>目标毫秒</th>
          <th>实际毫秒</th>
          <th>偏差毫秒</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="(s, i) in samples" :key="i">
          <td>{{ s.title }}</td>
          <td>{{ s.type }}</td>
          <td>{{ s.target }}</td>
          <td>{{ s.actual }}</td>
          <td>{{ s.delta }}</td>
        </tr>
      </tbody>
    </table>
    <BrainReplay :controller="player" :hits="clips" @open="player.open($event)" />
  </article>
</template>

<style scoped>
article.vb {
  max-width: 780px;
  margin: 24px auto;
  padding: 24px;
  background: var(--bg-card);
  color: var(--text-main);
  font-family: system-ui, sans-serif;
}
table {
  width: 100%;
  text-align: left;
  font-variant-numeric: tabular-nums;
  margin-bottom: 20px;
}
</style>
