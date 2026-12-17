<script setup>
import { computed, shallowRef, watch } from 'vue'
import { resolvePath } from '../brain.js'
const props = defineProps({ graph: Object })
const emit = defineEmits(['add'])
const focus = shallowRef(null)
const chosen = shallowRef(null)
const nodes = computed(() => new Map(props.graph.nodes.map((n) => [n.id, n])))
const edges = computed(() => new Map(props.graph.edges.map((e) => [e.id, e])))
const quotes = computed(() => new Map(props.graph.evidence.map((e) => [e.id, e])))
const refs = computed(
  () => chosen.value?.evidenceIds.map((id) => quotes.value.get(id)).filter(Boolean) || [],
)
const courses = computed(() => new Set(refs.value.map((e) => e.mediaId)).size)
const local = computed(() =>
  props.graph.edges.filter((e) => e.from === focus.value?.id || e.to === focus.value?.id),
)
const height = computed(() => Math.max(130, local.value.length * 74 + 24))
function choose(node) {
  if (!node) return
  chosen.value = focus.value = node
}
function neighbour(edge) {
  return nodes.value.get(edge.from === focus.value.id ? edge.to : edge.from)
}
function label(edge) {
  return edge
    ? [nodes.value.get(edge.from)?.name, edge.predicate, nodes.value.get(edge.to)?.name].join(' ')
    : '缺少关系证据'
}
function showEdge(edge) {
  if (!edge) return
  if (!local.value.includes(edge)) choose(nodes.value.get(edge.from))
  chosen.value = edge
}
watch(
  () => props.graph,
  (graph) => {
    // Center a two-hop path on its shared concept so both relations are visible.
    const [a, b] = graph.paths[0]?.edgeIds || []
    const first = edges.value.get(a) || graph.edges[0]
    const middle = b && first?.to === edges.value.get(b)?.from && nodes.value.get(first?.to)
    choose(middle || nodes.value.get(first?.from) || graph.nodes[0])
  },
  { immediate: true },
)
const routes = computed(() =>
  props.graph.paths.map((path) => ({ path, items: resolvePath(path, props.graph) })),
)
</script>
<template>
  <section class="vb-graph">
    <div class="vb-row">
      <h3 class="vb-grow">知识图谱</h3>
      <small>{{ graph.nodes.length }} 个概念 · {{ graph.edges.length }} 条关系</small>
    </div>
    <article v-for="({ path, items }, i) in routes" :key="i" class="vb-route">
      <div class="vb-row">
        <strong class="vb-grow">{{
          path.edgeIds.length === 2 ? '两跳路径 · 综合推断' : '直接关系'
        }}</strong>
        <button v-if="items.length" @click="emit('add', items)">按路径加入队列</button>
        <span v-else class="vb-warn">依据不足，无法完整回放</span>
      </div>
      <button
        v-for="(id, j) in path.edgeIds"
        :key="id"
        class="vb-link"
        :disabled="!edges.has(id)"
        @click="showEdge(edges.get(id))"
      >
        {{ j + 1 }}. {{ label(edges.get(id)) }}
      </button>
    </article>
    <p v-if="!graph.nodes.length" class="vb-empty">
      当前来源中没有匹配的概念。可以调整选课，或切换到跨视频检索查找原话。
    </p>
    <template v-else>
      <div class="vb-row vb-focus">
        <label for="vb-concept">中心概念</label>
        <select id="vb-concept" :value="focus.id" @change="choose(nodes.get($event.target.value))">
          <option v-for="n in graph.nodes" :key="n.id" :value="n.id">
            {{ n.name }} · {{ n.type }} {{ n.aliases?.join(' / ') }}
          </option>
        </select>
      </div>
      <div class="vb-map-wrap">
        <div class="vb-map" :style="{ height: height + 'px' }">
          <button
            class="vb-node vb-origin"
            :class="{ 'vb-active': chosen === focus }"
            @click="choose(focus)"
            :title="focus.name"
          >
            {{ focus.name }}
          </button>
          <template v-for="(edge, i) in local" :key="edge.id">
            <svg
              class="vb-edge"
              :class="{ 'vb-active': edge === chosen }"
              width="100%"
              height="100%"
              preserveAspectRatio="none"
              :viewBox="'0 0 1000 ' + height"
              aria-hidden="true"
            >
              <path
                :d="
                  'M 212 ' +
                  height / 2 +
                  ' C 365 ' +
                  height / 2 +
                  ' 354 ' +
                  (49 + i * 74) +
                  ' 460 ' +
                  (49 + i * 74) +
                  ' H 780'
                "
                class="vb-edge-hit"
                @click="showEdge(edge)"
              />
              <path
                :d="
                  'M 212 ' +
                  height / 2 +
                  ' C 365 ' +
                  height / 2 +
                  ' 354 ' +
                  (49 + i * 74) +
                  ' 460 ' +
                  (49 + i * 74) +
                  ' H 780'
                "
              />
            </svg>
            <button
              class="vb-edge-label"
              :class="{ 'vb-active': edge === chosen }"
              :style="{ top: 49 + i * 74 + 'px' }"
              :title="label(edge)"
              @click="showEdge(edge)"
            >
              {{ edge.to === focus.id ? '← ' : '' }}{{ edge.predicate
              }}{{ edge.from === focus.id ? ' →' : '' }}
            </button>
            <button
              class="vb-node vb-neighbour"
              :title="neighbour(edge)?.name"
              :style="{ top: 49 + i * 74 + 'px' }"
              @click="choose(neighbour(edge))"
            >
              {{ neighbour(edge)?.name }}
            </button>
          </template>
          <small v-if="!local.length" class="vb-unlinked">未找到有直接证据的关系</small>
        </div>
      </div>
      <p class="vb-caption">点击概念查看来源课程，点击连线或关系名称核对原话。</p>
      <div class="vb-row">
        <h3 class="vb-grow">{{ chosen.name || label(chosen) }}</h3>
        <small>{{ courses }} 门课 · {{ refs.length }} 条引文</small>
      </div>
      <p class="vb-caption" v-if="chosen.name">
        {{ [chosen.type, ...(chosen.aliases || [])].join(' · ') }}
      </p>
      <p v-if="!refs.length" class="vb-warn">当前范围缺少对应引文</p>
      <slot :items="refs"></slot>
    </template>
  </section>
</template>
