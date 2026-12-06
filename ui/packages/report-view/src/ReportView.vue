<script setup lang="ts">
import type { ReportData, ReportSection } from '@linked.archi/view-contracts';

withDefaults(defineProps<{ data: ReportData; showHeader?: boolean }>(), { showHeader: true });
defineSlots<{
  cell?(props: { column: string; row: ReportSection['rows'][number] }): unknown;
}>();
</script>

<template>
  <article class="report-module">
    <header v-if="showHeader">
      <span class="eyebrow">DATASET REPORT</span>
      <h2>{{ data.title }}</h2>
      <p>
        {{ data.evidence.synthetic ? 'Synthetic example' : data.evidence.datasetId }} · {{ data.evidence.revision }}
        <span v-if="data.evidence.truncated"> · Partial projection</span>
      </p>
    </header>
    <section v-for="section in data.sections" :key="section.id">
      <h3>{{ section.title }} <small>{{ section.rows.length }} rows</small></h3>
      <div class="table-scroll">
        <table :aria-label="section.title">
          <thead>
            <tr><th v-for="column in section.columns" :key="column" scope="col">{{ column }}</th></tr>
          </thead>
          <tbody>
            <tr v-for="(row, index) in section.rows" :key="index">
              <td v-for="column in section.columns" :key="column">
                <slot name="cell" :column="column" :row="row">{{ row[column] ?? '—' }}</slot>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-if="!section.rows.length">No rows in this section.</p>
    </section>
  </article>
</template>
