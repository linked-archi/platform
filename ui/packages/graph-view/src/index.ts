export { default as GraphView } from './GraphView.vue';
export { projectGraph, graphElements, type GraphOptions, type Direction } from './projection';
export const graphViewModule = { id: 'relationship-graph', title: 'Relationship graph', engine: 'cytoscape', schemaVersion: 1 } as const;
