<script setup>
import { computed, ref } from 'vue'

const props = defineProps({ members: Array, updating: Boolean })
const emit = defineEmits(['refresh', 'add', 'remove', 'retry', 'ask'])
const term = ref('')
const view = ref('all')
const columns = { textStatus: '文本索引', vectorStatus: '向量索引', graphStatus: '知识图谱' }
const labels = {
  PENDING: '待处理',
  RUNNING: '处理中',
  READY: '就绪',
  FAILED: '失败',
  PARTIAL: '部分可用',
}
function state(member) {
  const states = Object.keys(columns).map((key) => member[key])
  if (states.some((key) => ['PARTIAL', 'FAILED'].includes(key))) return 'issue'
  return states.every((key) => key === 'READY') ? 'ready' : 'busy'
}
const rows = computed(() => props.members.map((member) => ({ member, state: state(member) })))
const counts = computed(() => {
  const result = { all: rows.value.length, ready: 0, issue: 0, busy: 0 }
  for (const row of rows.value) result[row.state]++
  return result
})
const filtered = computed(() => {
  const match = term.value.trim().toLowerCase()
  return rows.value.filter(
    (row) =>
      (view.value === 'all' || row.state === view.value) &&
      row.member.title.toLowerCase().includes(match),
  )
})
function reset() {
  term.value = ''
  view.value = 'all'
}
</script>

<template>
  <section class="vb-panel course-admin" aria-label="管理库内课程">
    <header class="vb-row">
      <div class="vb-grow">
        <h2>
          库内课程 <small>{{ members.length }}</small>
        </h2>
      </div>
      <button
        class="refresh"
        :disabled="updating"
        aria-label="刷新课程状态"
        title="刷新课程状态"
        @click="emit('refresh')"
      >
        <svg viewBox="0 0 24 24"><path d="M21 10a9 9 0 1 0-2 8M21 4v6h-6" /></svg>
      </button>
      <button class="vb-primary" :disabled="updating" @click="emit('add')">＋ 添加课程</button>
    </header>
    <div v-if="!members.length" class="vb-empty">
      <h3>这个库中还没有课程</h3>
      <p>从视频资料库添加课程，索引就绪后即可在 Wiki 阅读或向 AI 助手提问。</p>
    </div>
    <template v-else>
      <div class="filters vb-row">
        <div class="vb-row" role="group" aria-label="筛选课程状态">
          <button
            v-for="(label, key) of {
              all: '全部',
              ready: '已就绪',
              busy: '处理中',
              issue: '需处理',
            }"
            :key="key"
            :aria-pressed="view === key"
            @click="view = key"
          >
            {{ label }} <span>{{ counts[key] }}</span>
          </button>
        </div>
        <label>
          <svg viewBox="0 0 24 24">
            <circle cx="10" cy="10" r="7" />
            <path d="m15 15 6 6" />
          </svg>
          <input
            v-model="term"
            aria-label="搜索库内课程"
            type="search"
            placeholder="搜索课程名称"
          />
        </label>
      </div>
      <table v-if="filtered.length" aria-label="课程索引状态">
        <thead>
          <tr>
            <th scope="col">课程名称</th>
            <th v-for="(title, k) of columns" :key="k" scope="col">{{ title }}</th>
            <th scope="col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="{ member: m, state: rowState } in filtered" :key="m.mediaId">
            <th scope="row">
              <div class="file">
                <svg viewBox="0 0 24 24">
                  <rect x="3" y="5" width="18" height="14" rx="3" />
                  <path d="M10 9v6l5-3z" />
                </svg>
                <span>{{ m.title }}</span>
              </div>
              <details v-if="m.message">
                <summary>索引详情</summary>
                {{ m.message }}
              </details>
            </th>
            <td v-for="(title, k) of columns" :key="k">
              <span class="column">{{ title }}</span>
              <span :class="['signal', m[k]]">{{ labels[m[k]] || m[k] }}</span>
            </td>
            <td>
              <div class="actions">
                <button v-if="rowState === 'issue'" :disabled="updating" @click="emit('retry', m)">
                  重建
                </button>
                <button
                  v-if="['READY', 'PARTIAL'].includes(m.textStatus)"
                  class="vb-link"
                  :disabled="updating"
                  :title="'只在「' + m.title + '」中提问'"
                  @click="emit('ask', m)"
                >
                  单课提问 ↗
                </button>
                <button
                  class="vb-link remove"
                  :disabled="updating"
                  :aria-label="'移出 ' + m.title"
                  @click="emit('remove', m)"
                >
                  移出
                </button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-else class="vb-empty" role="status">
        没有符合条件的课程 <button @click="reset">清除筛选</button>
      </div>
    </template>
  </section>
</template>

<style scoped>
.course-admin {
  padding: clamp(14px, 2vw, 26px);
}
h2 {
  font-size: 18px;
}
h2 small {
  padding: 2px 8px;
  background: var(--border-tech);
  border-radius: 6px;
  vertical-align: middle;
  margin-left: 5px;
}
svg {
  display: block;
  width: 17px;
  height: 17px;
  fill: none;
  stroke: currentColor;
  stroke-linecap: round;
  stroke-linejoin: round;
  stroke-width: 1.7;
  flex: none;
}
.refresh {
  padding: 10px;
  background: none;
}
.filters {
  justify-content: space-between;
  padding: 10px 0 17px;
}
.filters .vb-row {
  gap: 4px;
}
.filters button {
  background: none;
  border-color: transparent;
  color: var(--hint);
  padding: 6px 10px;
}
.filters button span {
  font-size: 12px;
  margin-left: 3px;
  opacity: 0.78;
}
.filters button[aria-pressed='true'] {
  background: var(--accent-soft);
  color: var(--accent);
  border-color: var(--accent-border);
}
.filters label {
  position: relative;
  min-width: 0;
}
.filters svg {
  position: absolute;
  left: 11px;
  color: var(--text-sub);
}
.filters input[type='search'] {
  width: 245px;
  font-size: 13px;
  padding: 8px 12px 8px 36px;
}
table {
  width: 100%;
  table-layout: fixed;
  border-spacing: 0;
  text-align: left;
  font-size: 13px;
}
td,
th {
  padding: 17px 10px;
  vertical-align: middle;
}
thead th {
  font-size: 12px;
  font-weight: 500;
  color: var(--hint);
  background: var(--surface-soft);
  padding-block: 11px;
}
thead th:first-child {
  width: 38%;
  border-radius: 7px 0 0 7px;
}
th:first-child {
  padding-left: 15px;
}
th:last-child {
  width: 213px;
  text-align: right;
  border-radius: 0 7px 7px 0;
}
td:last-child,
th:last-child {
  padding-right: 15px;
}
tbody tr:not(:last-child) > * {
  border-bottom: 1px solid var(--border-tech);
}
tbody tr:hover {
  background: var(--surface-soft);
}
.file {
  display: flex;
  align-items: center;
  gap: 12px;
  text-align: left;
  font-size: 14px;
}
.file svg {
  color: var(--text-main);
  background: var(--surface-soft);
  border-radius: 8px;
  padding: 8px;
  width: 34px;
  height: 34px;
}
details {
  margin-top: 8px;
  font-weight: 400;
  text-align: left;
}
.column {
  display: none;
}
.signal {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  color: var(--text-sub);
}
.signal::before {
  content: '';
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
  flex: none;
}
.READY::before {
  background: var(--accent);
}
.RUNNING {
  color: var(--course);
}
.PARTIAL,
.FAILED {
  color: var(--warning);
}
.actions {
  display: flex;
  gap: 14px;
  align-items: center;
  justify-content: flex-end;
}
.actions button {
  white-space: nowrap;
}
.actions .remove:hover:not(:disabled) {
  color: var(--danger);
}
@container workspace (max-width: 930px) {
  thead th:first-child {
    width: 30%;
  }
  .actions {
    gap: 9px;
  }
  th:last-child {
    width: 195px;
  }
}
@container workspace (max-width: 780px) {
  .filters label,
  .filters input[type='search'] {
    width: 100%;
  }
  .filters button {
    padding: 5px 7px;
    font-size: 12px;
  }
  .filters .vb-row {
    gap: 2px;
  }
  table,
  tbody {
    display: block;
  }
  thead {
    position: absolute;
    clip-path: inset(100%);
    height: 1px;
    overflow: hidden;
  }
  tbody tr {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    border-top: 1px solid var(--line);
    padding: 14px 0;
    gap: 12px;
  }
  tbody tr:last-child {
    padding-bottom: 0;
  }
  tbody tr:not(:last-child) > * {
    border-bottom: none;
  }
  tbody tr th:first-child,
  tbody tr td:last-child {
    grid-column: 1/-1;
    padding: 0;
  }
  td,
  th {
    padding: 0;
  }
  .column {
    display: block;
    color: var(--hint);
    font-size: 11px;
    margin-bottom: 3px;
  }
  .actions {
    gap: 18px;
  }
}
</style>
