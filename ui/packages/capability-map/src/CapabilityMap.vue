<script setup lang="ts">
import { computed } from 'vue';
import { hierarchy, treemap } from 'd3-hierarchy';
import { overlayColor, displayValue, type CapabilityData, type MapDefinition } from '@linked.archi/view-contracts';
import { buildForest, filterForest, type Occurrence } from './hierarchy';
import CapabilityBranch from './CapabilityBranch.vue';
const props = defineProps<{ data: CapabilityData; definition: MapDefinition; search?: string; selected?: string }>();
const emit = defineEmits<{ select: [iri: string] }>();
defineSlots<{ card?(props: { capability: Occurrence['capability'] }): unknown }>();
const forest = computed(() => buildForest(props.data.capabilities));
const visible = computed(() => filterForest(forest.value.roots, props.search ?? ''));
const overlay = computed(() => props.data.overlays.find(o => o.id === props.definition.overlayId));
const rows = computed(() => props.data.capabilities.filter(c => c.label.toLowerCase().includes((props.search ?? '').trim().toLowerCase())));
const tiles = computed(() => {
  const root = hierarchy<{ children: Occurrence[]; capability?: Occurrence['capability'] }>({ children: visible.value }, d => d.children);
  root.sum(d => d.children.length ? 0 : 1);
  return treemap<{ children: Occurrence[]; capability?: Occurrence['capability'] }>().size([1000, 580]).padding(7)(root).leaves().filter(n => n.data.capability);
});
</script>
<template>
  <section class="capability-module" :aria-label="definition.title">
    <div v-if="data.overlays.length && overlay" class="legend">
      <strong>{{ overlay.label }}</strong>
      <span v-if="overlay.kind === 'numeric'">{{ overlay.min ?? 0 }} <span class="scale"></span> {{ overlay.max ?? 1 }}</span>
      <span v-else-if="overlay.kind === 'categorical'">{{ Object.keys(overlay.colors ?? {}).join(' · ') }}</span>
      <span v-else>Recorded values</span><span class="missing">■ No data</span>
    </div>
    <p v-for="warning in forest.warnings" :key="warning" class="notice">{{ warning }}</p>
    <p v-if="definition.overlayId && !overlay" class="notice">This dataset does not provide the selected overlay.</p>
    <div v-if="!rows.length" class="empty">No capabilities match this view.</div>
    <div v-else-if="definition.layout === 'landscape'" class="landscape">
      <CapabilityBranch v-for="root in visible" :key="root.key" :node="root" :overlay="overlay" :selected="selected" @select="emit('select', $event)">
        <template v-if="$slots.card" #card="props"><slot name="card" v-bind="props" /></template>
      </CapabilityBranch>
    </div>
    <div v-else-if="definition.layout === 'treemap'">
      <p class="layout-note">Equal-area layout of displayed leaves. Shared capabilities may have more than one occurrence.</p>
      <svg class="capability-svg" viewBox="0 0 1000 580" xmlns="http://www.w3.org/2000/svg" role="group" aria-label="Capability treemap">
        <g v-for="(tile, index) in tiles" :key="index" role="button" tabindex="0" :aria-label="tile.data.capability!.label" @click="emit('select', tile.data.capability!.iri)" @keydown.enter="emit('select', tile.data.capability!.iri)" @keydown.space.prevent="emit('select', tile.data.capability!.iri)">
          <rect :x="tile.x0" :y="tile.y0" :width="tile.x1-tile.x0" :height="tile.y1-tile.y0" rx="6" :fill="overlayColor(tile.data.capability!, overlay)" :stroke="selected === tile.data.capability!.iri ? '#d55342' : '#cbd5e1'" :stroke-width="selected === tile.data.capability!.iri ? 3 : 1" />
          <text :x="tile.x0+12" :y="tile.y0+27" fill="#1b2c3d" font-size="14">{{ tile.data.capability!.label.slice(0, Math.max(3, Math.floor((tile.x1-tile.x0-20)/8))) }}</text>
          <text v-if="overlay" :x="tile.x0+12" :y="tile.y0+49" fill="#1b2c3d" font-size="12">{{ displayValue(tile.data.capability!.values[overlay.id]).slice(0, 24) }}</text>
          <title>{{ tile.data.capability!.label }}</title>
        </g>
      </svg>
    </div>
    <div v-else class="matrix-scroll"><table><thead><tr><th>Capability</th><th v-for="layer in data.overlays" :key="layer.id">{{ layer.label }}</th></tr></thead><tbody><tr v-for="cap in rows" :key="cap.iri"><td><button class="cell-link" @click="emit('select', cap.iri)">{{ cap.label }}</button></td><td v-for="layer in data.overlays" :key="layer.id" :style="{ background: overlayColor(cap, layer) }">{{ displayValue(cap.values[layer.id]) }}</td></tr></tbody></table><p v-if="!data.overlays.length" class="notice">No overlay values are available from this data source.</p></div>
  </section>
</template>
