import type { CapabilityData, GraphData, ReportData } from '@linked.archi/view-contracts';
export function overviewReport(capabilities: CapabilityData, graph: GraphData): ReportData {
  return {
    title: 'Architecture inventory', evidence: { ...graph.evidence, truncated: graph.evidence.truncated || capabilities.evidence.truncated, warnings: [...new Set([...graph.evidence.warnings, ...capabilities.evidence.warnings])] },
    sections: [
      { id: 'summary', title: 'Projection summary', columns: ['Measure', 'Value'], rows: [
        { Measure: 'Capabilities in projection', Value: capabilities.capabilities.length },
        { Measure: 'Entities in projection', Value: graph.nodes.length },
        { Measure: 'Relationships in projection', Value: graph.edges.length },
        { Measure: 'Available overlays', Value: capabilities.overlays.length }
      ] },
      { id: 'capabilities', title: 'Capability inventory', columns: ['Capability', 'Parents', 'IRI'], rows: capabilities.capabilities.map(c => ({ Capability: c.label, Parents: c.parentIds.length, IRI: c.iri })) },
      { id: 'relationships', title: 'Relationship inventory', columns: ['Relationship', 'Source', 'Target', 'IRI'], rows: graph.edges.map(e => ({ Relationship: e.label, Source: graph.nodes.find(n => n.iri === e.source)?.label ?? e.source, Target: graph.nodes.find(n => n.iri === e.target)?.label ?? e.target, IRI: e.iri })) }
    ]
  };
}
