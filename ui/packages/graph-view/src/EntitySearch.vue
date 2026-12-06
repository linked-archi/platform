<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, useId, watch } from 'vue';
import type { GraphNode } from '@linked.archi/view-contracts';
import { searchGraphNodes, shortType } from '@linked.archi/graph-core';
const props = defineProps<{ nodes: GraphNode[]; label: string; placeholder?: string; searchEntities?: (query: string, signal: AbortSignal) => Promise<GraphNode[]> }>();
const emit = defineEmits<{ choose: [iri: string]; search: [query: string] }>();
const query = defineModel<string>({ default: '' });
const id = useId(), input = ref<HTMLInputElement>(), open = ref(false), active = ref(0);
const remote = ref<GraphNode[]>([]), loading = ref(false), failure = ref('');
const results = computed(() => {
  const local = searchGraphNodes(props.nodes, query.value);
  if (!props.searchEntities) return local;
  // Show snapshot matches immediately; the import index can add further results.
  return [...new Map([...local, ...remote.value].map(node => [node.iri, node])).values()].slice(0, 25);
});
let request: AbortController | undefined, timer: ReturnType<typeof setTimeout> | undefined;
function cancel() { clearTimeout(timer); request?.abort(); }
watch([query, () => props.searchEntities], () => {
  cancel(); remote.value = []; failure.value = ''; loading.value = false;
  if (!props.searchEntities || !query.value.trim()) return;
  const controller = request = new AbortController(), search = props.searchEntities, text = query.value.trim();
  loading.value = true;
  timer = setTimeout(async () => {
    try { const nodes = await search(text, controller.signal); if (!controller.signal.aborted) remote.value = nodes; }
    catch (reason) { if (!controller.signal.aborted) failure.value = reason instanceof Error ? reason.message : 'Search unavailable.'; }
    finally { if (!controller.signal.aborted) loading.value = false; }
  }, 200);
});
onBeforeUnmount(cancel);
function choose(iri: string) { emit('choose', iri); query.value = ''; open.value = false; input.value?.focus(); }
function keydown(event: KeyboardEvent) {
  if (event.key === 'Escape') { open.value = false; event.stopPropagation(); return; }
  if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
    event.preventDefault(); open.value = !!query.value.trim();
    active.value = Math.max(0, Math.min(results.value.length - 1, active.value + (event.key === 'ArrowDown' ? 1 : -1)));
  } else if (event.key === 'Enter' && open.value && results.value[active.value]) { event.preventDefault(); choose(results.value[active.value].iri); }
}
watch(active, async () => { await nextTick(); document.getElementById(id + '-' + active.value)?.scrollIntoView({ block: 'nearest' }); });
watch(() => props.nodes, () => { query.value = ''; open.value = false; });
defineExpose({ focus: () => input.value?.focus() });
</script>
<template>
  <div class="entity-search">
    <label :for="id">{{ label }}</label>
    <input :id="id" ref="input" v-model="query" type="search" maxlength="256" role="combobox" :aria-label="label" :placeholder="placeholder ?? 'Name, type or IRI…'" autocomplete="off" spellcheck="false"
      aria-autocomplete="list" :aria-expanded="open && !!query.trim()" :aria-controls="id + '-results'" :aria-activedescendant="open && results[active] ? id + '-' + active : undefined"
      @input="active = 0; open = true; emit('search', query)" @focus="open = !!query.trim()" @blur="open = false" @keydown="keydown">
    <ul v-if="open && query.trim()" :id="id + '-results'" role="listbox" :aria-label="label + ' results'">
      <li v-for="(node, index) in results" :id="id + '-' + index" :key="node.iri" role="option" :aria-selected="active === index" @mousedown.prevent="choose(node.iri)" @mouseenter="active = index">
        <strong>{{ node.label }}</strong><small>{{ shortType(node.type) }}</small><span :title="node.iri">{{ node.iri }}</span>
      </li>
      <li v-if="loading || failure || !results.length" class="no-results" role="presentation" aria-live="polite">{{ loading ? 'Searching the import…' : failure || (searchEntities ? 'No matching entity in this import.' : 'No matching entity in the loaded dataset.') }}</li>
    </ul>
  </div>
</template>
<style scoped>
.entity-search{position:relative;min-width:0;text-align:left;width:100%}label{display:block;font-size:11px;color:var(--la-muted,#52677b);margin-bottom:5px}input{font:inherit;font-size:13px;box-sizing:border-box;width:100%;min-width:0;min-height:36px;padding:8px 10px;border:1px solid var(--la-line,#e2e8f0);border-radius:6px;color:var(--la-ink,#1b2c3d);background:white}input:focus-visible{outline:2px solid #008a79;outline-offset:1px}ul{position:absolute;z-index:30;top:100%;left:0;width:100%;min-width:240px;max-height:320px;overflow:auto;list-style:none;padding:4px;margin:4px 0;background:#fff;border:1px solid var(--la-line,#e2e8f0);border-radius:8px;box-shadow:0 8px 28px #101f2e25}li{padding:9px;cursor:pointer;display:grid;gap:3px;overflow-wrap:anywhere;color:var(--la-ink,#1b2c3d)}li[aria-selected=true]{background:#e6f7f3;border-radius:5px}strong{font-size:13px;font-weight:600}small,span{font-size:10px;color:#52677b}span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.no-results{font-size:12px;cursor:default}
</style>
