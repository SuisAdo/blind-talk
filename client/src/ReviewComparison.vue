<script setup>
// 复练对照展示：把后端给出的初练与复练证据、结论和建议呈现给用户。
// 不在浏览器重新判断是否掌握，待确认状态沿用后端结果。
defineProps({
  comparison: { type: Object, required: true },
})

const outcomes = {
  IMPROVED: '理解改善',
  RETAINED: '仍能说明',
  NEEDS_PRACTICE: '仍需复练',
  UNCERTAIN: '待确认',
}

const verdicts = {
  CORRECT: '已说明',
  MISSING: '待补充',
  WRONG: '需纠正',
  UNCERTAIN: '待确认',
}
</script>

<template>
  <section class="card comparison" aria-labelledby="review-comparison-title">
    <p class="eyebrow">同一考查点 · 复练前后对照</p>
    <div class="row">
      <h2 id="review-comparison-title">{{ comparison.checkpoint }}</h2>
      <span class="tag">{{ outcomes[comparison.outcome] }}</span>
    </div>
    <div class="evidence-grid">
      <article v-for="[title, evidence] in [
        ['上次作答', comparison.initial],
        ['本次复练', comparison.review],
      ]" :key="title">
        <h3>{{ title }}</h3>
        <p v-if="evidence.prompt">{{ evidence.prompt }}</p>
        <strong>{{ verdicts[evidence.verdict] }}</strong>
        <blockquote v-if="evidence.quote">{{ evidence.quote }}</blockquote>
        <p v-else class="no-evidence">缺少可核验的原话证据。</p>
      </article>
    </div>
    <div v-if="comparison.suggestion" class="finding">
      <strong>下次练什么</strong>
      <p>{{ comparison.suggestion }}</p>
    </div>
  </section>
</template>

<style scoped>
.comparison {
  margin-top: 18px;
}

.evidence-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
}

.evidence-grid article {
  border-top: 1px solid #e0e6e1;
}

.no-evidence {
  color: #65716a;
}

@media (max-width: 600px) {
  .evidence-grid {
    grid-template-columns: 1fr;
  }
}
</style>
