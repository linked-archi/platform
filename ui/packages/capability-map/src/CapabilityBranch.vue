<script setup lang="ts">
import { computed, ref } from 'vue';
import { overlayColor, displayValue, type Overlay } from '@linked.archi/view-contracts';
import type { Occurrence } from './hierarchy';
const props = defineProps<{ node: Occurrence; overlay?: Overlay; selected?: string }>();
const emit = defineEmits<{ select: [iri: string] }>();
defineSlots<{ card?(props: { capability: Occurrence['capability'] }): unknown }>();
const collapsed = ref(false);
const cardStyle = computed(() => props.overlay ? { background: overlayColor(props.node.capability, props.overlay) } : undefined);
</script>
<template>
  <div class="branch">
    <div class="branch-heading">
      <div v-if="$slots.card" class="cap-card" :class="{ selected: selected === node.capability.iri }" :style="cardStyle">
        <slot name="card" :capability="node.capability" />
        <span v-if="node.cycle" class="cycle">Cycle</span>
      </div>
      <button v-else type="button" class="cap-card" :class="{ selected: selected === node.capability.iri }" :style="cardStyle" @click="emit('select', node.capability.iri)">
        <span class="cap-label">{{ node.capability.label }}</span>
        <span v-if="overlay" class="cap-value">{{ displayValue(node.capability.values[overlay.id]) }}</span>
        <span v-if="node.cycle" class="cycle">Cycle</span>
      </button>
      <button v-if="node.children.length" type="button" class="collapse" :aria-label="`${collapsed ? 'Expand' : 'Collapse'} ${node.capability.label}`" :aria-expanded="!collapsed" @click="collapsed = !collapsed">{{ collapsed ? '+' : '−' }}</button>
    </div>
    <div v-if="!collapsed && node.children.length" class="children">
      <CapabilityBranch v-for="child in node.children" :key="child.key" :node="child" :overlay="overlay" :selected="selected" @select="emit('select', $event)">
        <template v-if="$slots.card" #card="props"><slot name="card" v-bind="props" /></template>
      </CapabilityBranch>
    </div>
  </div>
</template>
