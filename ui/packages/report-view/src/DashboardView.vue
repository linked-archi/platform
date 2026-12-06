<script setup lang="ts">
import { computed } from 'vue';
import { evaluateQuestion, type DashboardDefinition, type GraphData, type QuestionResult } from '@linked.archi/view-contracts';
const props = defineProps<{ data: GraphData; definition: DashboardDefinition; selected?: string }>();
const emit = defineEmits<{ select: [iri: string] }>();
const results = computed(() => {
  const cache = new Map<string, QuestionResult>();
  return props.definition.widgets.map(widget => {
    if (!cache.has(widget.question)) cache.set(widget.question, evaluateQuestion(widget.question, props.data));
    return { widget, result: cache.get(widget.question)! };
  });
});
const kpis = computed(() => results.value.filter(r => r.widget.renderer === 'kpi'));
const panels = computed(() => results.value.filter(r => r.widget.renderer !== 'kpi'));
const pct = (r: QuestionResult) => r.population ? Math.round(100 * r.count / r.population) : 0;
const maxValue = (r: QuestionResult) => Math.max(1, ...r.rows.map(x => x.value ?? 0));
const ROWS = 50;
</script>
<template>
  <article class="dashboard-module">
    <header><span class="eyebrow">MODEL HEALTH · DASHBOARD PROTOTYPE</span><h2>{{ definition.title }}</h2>
      <p>{{ data.evidence.synthetic ? 'Synthetic example' : data.evidence.datasetId }} · {{ data.evidence.revision }} · {{ data.nodes.length }} elements · {{ data.edges.length }} relationships<span v-if="data.evidence.truncated"> · Partial projection: counts are lower bounds</span></p>
      <p class="method">Answers follow the core model questions, computed from the loaded graph projection. Each card states what its answer does not prove.</p>
    </header>
    <section class="kpis">
      <div v-for="{ widget, result } in kpis" :key="widget.id" class="kpi" :class="[result.question.severity, result.status]" :title="result.question.method">
        <span class="kpi-label">{{ widget.title ?? result.question.title }}</span>
        <strong v-if="result.status === 'answered'">{{ result.count }}</strong><strong v-else>Unknown</strong>
        <span v-if="result.status === 'answered'" class="kpi-sub">of {{ result.population }} {{ result.populationLabel }} · {{ pct(result) }}%</span>
        <span v-else class="kpi-sub">{{ result.reason }}</span>
        <small>Does not prove: {{ result.question.doesNotProve }}</small>
      </div>
    </section>
    <section class="panels">
      <div v-for="{ widget, result } in panels" :key="widget.id" class="panel-card" :class="{ wide: widget.renderer === 'bar' }">
        <h3>{{ widget.title ?? result.question.title }} <span v-if="result.status === 'answered'">{{ result.rows.length }} rows</span></h3>
        <p v-if="result.status === 'unavailable'" class="unavailable">{{ result.reason }}</p>
        <template v-else-if="widget.renderer === 'bar'">
          <div v-for="row in result.rows" :key="row.label" class="bar-row"><span class="bar-label">{{ row.label }}</span><span class="bar-track"><span class="bar-fill" :style="{ width: (100 * (row.value ?? 0) / maxValue(result)) + '%' }"></span></span><span class="bar-value">{{ row.value }}</span></div>
          <p v-if="!result.rows.length" class="empty">The projection contains no elements.</p>
        </template>
        <template v-else>
          <div class="table-scroll"><table><thead><tr><th>Element</th><th>Type</th><th v-if="result.rows.some(r => r.detail)">Note</th></tr></thead><tbody>
            <tr v-for="(row, i) in result.rows.slice(0, ROWS)" :key="(row.iri ?? row.label) + i" :class="{ active: row.iri && row.iri === selected }">
              <td><button v-if="widget.select && row.iri" class="link" :title="row.iri" @click="emit('select', row.iri)">{{ row.label }}</button><span v-else>{{ row.label }}</span></td>
              <td>{{ row.type ?? '—' }}</td><td v-if="result.rows.some(r => r.detail)">{{ row.detail ?? '' }}</td></tr>
          </tbody></table></div>
          <p v-if="result.rows.length > ROWS" class="empty">Showing {{ ROWS }} of {{ result.rows.length }}.</p>
          <p v-if="!result.rows.length" class="empty">No findings in this projection.</p>
        </template>
        <small>Does not prove: {{ result.question.doesNotProve }}</small>
      </div>
    </section>
  </article>
</template>
<style scoped>
.dashboard-module{color:var(--la-ink,#1b2c3d)}.eyebrow{font-size:10px;letter-spacing:.16em;color:var(--la-link,#1f7e94)}h2{font-size:27px;font-weight:550;margin:10px 0}header p{font-size:12px;color:var(--la-muted,#52677b);margin:4px 0}.method{font-style:italic}
.kpis{display:grid;grid-template-columns:repeat(auto-fill,minmax(190px,1fr));gap:14px;margin-top:24px}
.kpi{border:1px solid var(--la-line,#e2e8f0);border-left:4px solid #9fb3c4;border-radius:8px;padding:14px;display:flex;flex-direction:column;gap:6px;background:#fff}
.kpi.info{border-left-color:#1f7e94}.kpi.warning{border-left-color:#d9a33a}.kpi.violation{border-left-color:#d4614f}.kpi.unavailable{border-left-style:dashed;background:var(--la-bg,#f5f7fb)}
.kpi-label{font-size:12px;color:var(--la-muted,#52677b)}.kpi strong{font-size:30px;font-weight:600}.kpi-sub{font-size:12px}small{font-size:11px;color:var(--la-muted,#52677b);line-height:1.4;display:block;margin-top:auto}
.panels{display:grid;grid-template-columns:repeat(auto-fill,minmax(360px,1fr));gap:16px;margin-top:22px}
.panel-card{border:1px solid var(--la-line,#e2e8f0);border-radius:8px;padding:16px;background:#fff;display:flex;flex-direction:column;gap:10px;min-width:0}.panel-card.wide{grid-column:1/-1}
h3{font-size:15px;font-weight:600;margin:0;display:flex;justify-content:space-between;gap:12px}h3 span{font-weight:400;font-size:12px;color:var(--la-muted,#52677b)}
.bar-row{display:grid;grid-template-columns:minmax(120px,240px) 1fr 48px;gap:10px;align-items:center;font-size:13px}.bar-label{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.bar-track{background:var(--la-bg,#f5f7fb);height:12px;border-radius:6px;overflow:hidden}.bar-fill{display:block;height:100%;background:var(--la-link,#1f7e94)}.bar-value{text-align:right}
.table-scroll{overflow:auto;max-height:340px}table{width:100%;border-collapse:collapse;font-size:13px}th,td{text-align:left;padding:8px 10px;border-bottom:1px solid var(--la-line,#e2e8f0);overflow-wrap:anywhere}th{background:var(--la-bg,#f5f7fb);color:var(--la-muted,#52677b);font-weight:500;position:sticky;top:0}tr.active td{background:#eef7f5}
.link{background:none;border:0;padding:0;color:var(--la-link,#1f7e94);cursor:pointer;text-align:left;font:inherit}.link:hover{text-decoration:underline}.empty,.unavailable{font-size:12px;color:var(--la-muted,#52677b)}
</style>
