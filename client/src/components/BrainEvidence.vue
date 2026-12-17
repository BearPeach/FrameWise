<script setup>
import { interval } from '../brain.js'
defineProps({ items: Array, numbers: Map, queued: Set, ranked: Boolean })
const emit = defineEmits(['open', 'add'])
</script>
<template>
  <article class="vb-evidence" v-for="item in items" :key="item.id">
    <div class="vb-row">
      <span class="vb-number">[{{ numbers.get(item.id) }}]</span>
      <strong class="vb-grow">{{ item.title }}</strong>
      <span class="vb-badge">{{
        item.source === 'VISION' ? '画面推断 · 待核实' : item.source
      }}</span>
    </div>
    <p>{{ item.quote || item.transcript || item.ocrTexts?.join(' ') }}</p>
    <div class="vb-row">
      <button class="vb-link vb-clock" @click="emit('open', item)">▶ {{ interval(item) }}</button>
      <small class="vb-grow" v-if="ranked">
        {{
          [
            item.textRank && '关键词 #' + item.textRank,
            item.vectorRank && '向量 #' + item.vectorRank,
          ]
            .filter(Boolean)
            .join(' · ')
        }}
      </small>
      <button :disabled="queued.has(item.id)" @click="emit('add', [item])">
        {{ queued.has(item.id) ? '已入队' : '＋ 加入队列' }}
      </button>
    </div>
    <details
      v-if="item.source !== 'VISION' && (item.transcript !== item.quote || item.ocrTexts?.length)"
    >
      <summary>查看片段全文</summary>
      <p v-if="item.transcript">{{ item.transcript }}</p>
      <p v-if="item.ocrTexts?.length">画面文字 · {{ item.ocrTexts.join(' / ') }}</p>
    </details>
  </article>
</template>
