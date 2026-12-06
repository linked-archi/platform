export { default as CapabilityMap } from './CapabilityMap.vue';
export { buildForest, filterForest } from './hierarchy';
export const capabilityMapModule = { id: 'capability-map', title: 'Capability maps', layouts: ['landscape', 'treemap', 'matrix'], schemaVersion: 1 } as const;
