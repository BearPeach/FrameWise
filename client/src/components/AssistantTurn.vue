<script setup>
import { computed, ref } from 'vue'
import BrainGraph from './BrainGraph.vue'
import BrainEvidence from './BrainEvidence.vue'
import { interval } from '../brain.js'

const props = defineProps({
  turn: Object,
  queued: Set,
  active: Boolean,
  busy: Boolean,
  drafting: Boolean,
})
const emit = defineEmits(['open', 'add', 'path', 'restore', 'edit'])
const expanded = ref(props.turn.browse)
const result = computed(() => props.turn.result)
const answer = computed(() => result.value?.answer)
const graph = computed(() => answer.value?.graph)
// A checked graph path already explains the relationship. Avoid duplicating it with draft prose.
const claims = computed(() => {
  const rows = answer.value?.claims || []
  if (!props.turn.agent || !graph.value?.paths?.length || !rows.some((c) => c.kind === 'RELATION'))
    return rows
  return rows.filter((c) => c.kind !== 'SYNTHESIS')
})
const warnings = computed(() => {
  const unique = new Set([...(answer.value?.warnings || []), ...(graph.value?.warnings || [])])
  for (const claim of answer.value?.claims || []) unique.delete(claim.text)
  return [...unique]
})
const evidence = computed(() => {
  const all = new Map()
  for (const item of [...(answer.value?.hits || []), ...(graph.value?.evidence || [])])
    if (!all.has(item.id)) all.set(item.id, item)
  return all
})
const numbers = computed(() => new Map([...evidence.value.keys()].map((key, i) => [key, i + 1])))
const groups = computed(() => {
  const courses = new Map()
  for (const item of evidence.value.values()) {
    if (!courses.has(item.mediaId)) courses.set(item.mediaId, [])
    courses.get(item.mediaId).push(item)
  }
  return [...courses.values()]
})
const claimName = {
  VISION: '画面推断',
  SYNTHESIS: '综合回答',
  QUOTE: '原文',
  RELATION: '关系',
  INFERENCE: '综合推断',
  GAP: '证据缺口',
  REFUSAL: '依据不足',
}
</script>
<template>
  <article class="va-turn">
    <div class="va-user">{{ turn.question || '浏览关系证据' }}</div>
    <div class="va-attribution">
      {{ turn.context?.title || turn.label }} ·
      {{ turn.browse ? '查图' : turn.agent ? '深度思考' : '快速问答' }}
    </div>
    <button v-if="!active" class="vb-link" :disabled="busy" @click="emit('restore', turn)">
      切回「{{ turn.label }}」查看回答 ↗
    </button>
    <div v-else-if="turn.error" class="vb-warn" role="status">
      {{ turn.error }}
      <button class="vb-link" @click="emit('edit', turn.question)">重新编辑</button>
    </div>
    <div v-else-if="!result" role="status" class="va-thinking">
      <i></i>{{ turn.agent ? '正在拆解问题并查证课程原文…' : '正在查找相关片段…' }}
    </div>
    <template v-else>
      <div class="vb-row va-answer-head">
        <strong>FrameWise</strong
        ><small
          >{{ evidence.size }} 条引文<span v-if="answer.elapsedMs != null">
            · {{ answer.elapsedMs }} ms</span
          ></small
        >
      </div>
      <details v-if="result.steps?.length" class="va-steps">
        <summary>
          {{ turn.agent ? '深度思考记录' : '检索记录' }} · {{ result.steps.length }} 步
        </summary>
        <ol>
          <li v-for="(step, i) in result.steps" :key="i">
            <strong>{{ step.title }}</strong> {{ step.detail }}
          </li>
        </ol>
        <p v-if="result.effectiveQuery && result.effectiveQuery !== turn.question">
          实际检索词 · {{ result.effectiveQuery }}
        </p>
      </details>
      <p v-for="msg in warnings" :key="msg" class="vb-warn">
        {{ msg }}
      </p>
      <div
        v-for="(claim, i) in claims"
        :key="i"
        class="vb-answer"
        :class="{ 'vb-gap': ['REFUSAL', 'GAP'].includes(claim.kind) }"
      >
        <strong v-if="claim.kind !== 'QUOTE' && (i === 0 || claims[i - 1].kind !== claim.kind)">{{
          claimName[claim.kind] || '摘要'
        }}</strong>{{ claim.text }}
        <button
          v-for="id in claim.evidenceIds"
          :key="id"
          class="vb-link"
          :disabled="!evidence.has(id)"
          :title="
            claim.quotes
              ?.filter((q) => q.id === id)
              .map((q) => q.text)
              .join(' / ') || evidence.get(id)?.title
          "
          @click="emit('open', evidence.get(id))"
        >
          [{{ numbers.get(id) || '失效' }}]
        </button>
        <details v-if="claim.quotes?.length" class="vb-caption">
          <summary>核对本条引文</summary>
          <div v-for="(q, j) in claim.quotes" :key="j">
            [{{ numbers.get(q.id) }}]「{{ q.text }}」
          </div>
        </details>
      </div>
      <button
        v-if="turn.question && claims.some((c) => c.kind === 'REFUSAL')"
        class="vb-link"
        :disabled="busy || drafting"
        :title="drafting ? '输入框中已有草稿' : '将原问题放回输入框，不会自动发送'"
        @click="emit('edit', turn.question)"
      >
        修改问题
      </button>
      <button
        v-if="graph?.nodes?.length"
        class="va-relations"
        :aria-expanded="expanded"
        @click="expanded = !expanded"
      >
        {{ expanded ? '收起关系证据' : '查看关系证据' }} · {{ graph.edges.length }} 条关系
      </button>
      <BrainGraph
        v-if="expanded && graph?.nodes.length"
        :graph="graph"
        @add="emit('path', $event)"
        v-slot="{ items }"
      >
        <BrainEvidence
          :items="items"
          :numbers="numbers"
          :queued="queued"
          @add="emit('add', $event)"
          @open="emit('open', $event)"
        />
      </BrainGraph>
      <p v-if="!evidence.size && !answer.claims.length" class="vb-caption">
        没有找到可引用的{{ turn.browse ? '关系' : '片段' }}，请调整课程范围或换个关键词。
      </p>
      <details v-if="evidence.size" class="va-sources">
        <summary>原片出处 · {{ groups.length }} 门课 · {{ evidence.size }} 条引文</summary>
        <div v-for="items in groups" :key="items[0].mediaId" class="vb-row">
          <strong>{{ items[0].title }}</strong>
          <button
            v-for="e in items"
            :key="e.id"
            class="vb-link vb-clock"
            :title="e.quote"
            @click="emit('open', e)"
          >
            [{{ numbers.get(e.id) }}] {{ interval(e) }}
          </button>
        </div>
        <BrainEvidence
          ranked
          :items="[...evidence.values()]"
          :numbers="numbers"
          :queued="queued"
          @add="emit('add', $event)"
          @open="emit('open', $event)"
        />
      </details>
    </template>
  </article>
</template>
