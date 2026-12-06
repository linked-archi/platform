import type { GraphNode } from '@linked.archi/view-contracts';

// Stable notation colours: adding/removing a type must not recolour other types.
const layers = [
  { name: 'Strategy', fill: '#f5d68b', line: '#97751d', types: 'Capability Resource CourseOfAction ValueStream' },
  { name: 'Business', fill: '#f6e79a', line: '#99821d', types: 'BusinessActor BusinessRole BusinessCollaboration BusinessInterface BusinessProcess BusinessFunction BusinessInteraction BusinessEvent BusinessService BusinessObject Contract Representation Product' },
  { name: 'Application', fill: '#aadfe9', line: '#287d94', types: 'Application ApplicationComponent ApplicationCollaboration ApplicationInterface ApplicationFunction ApplicationInteraction ApplicationProcess ApplicationEvent ApplicationService DataObject' },
  { name: 'Technology', fill: '#b5dfbf', line: '#397b4e', types: 'Node Device SystemSoftware TechnologyCollaboration TechnologyInterface Path CommunicationNetwork TechnologyFunction TechnologyProcess TechnologyInteraction TechnologyEvent TechnologyService Artifact' },
  { name: 'Physical', fill: '#a0d2b1', line: '#397b4e', types: 'Equipment Facility DistributionNetwork Material' },
  { name: 'Motivation', fill: '#d8c9ed', line: '#8061a8', types: 'Stakeholder Driver Assessment Goal Outcome Principle Requirement Constraint Meaning Value' },
  { name: 'Implementation', fill: '#f1c6bd', line: '#b16555', types: 'WorkPackage Deliverable ImplementationEvent Plateau Gap' }
];
export const shortType = (type: string) => type.split(/[\/#:]/).pop() || 'Entity';
export function nodeColour(type: string) {
  const local = shortType(type);
  // Foreign notation classes sharing names (e.g. UML Node) are not ArchiMate layers.
  const archimate = !type.includes('://') || type.startsWith('https://meta.linked.archi/archimate3/onto#');
  const layer = archimate ? layers.find(item => item.types.split(' ').includes(local)) : undefined;
  if (layer) return layer;
  if (type.includes('/bpmn')) return { name: 'BPMN', fill: '#b7e6dd', line: '#257d6b' };
  if (type.includes('/uml')) return { name: 'UML', fill: '#c6daf1', line: '#4d73a1' };
  return { name: 'Other', fill: '#dbe2e9', line: '#748697' };
}

export function cardLabel(label: string): string {
  const words = label.trim().split(/\s+/), lines: string[] = [];
  let line = '';
  for (const word of words) {
    if ((line + ' ' + word).trim().length <= 25) line = (line + ' ' + word).trim();
    else {
      if (line) lines.push(line);
      line = word.length > 25 ? word.slice(0, 24) + '…' : word;
    }
  }
  if (line) lines.push(line);
  if (lines.length > 3) return [...lines.slice(0, 2), lines[2].slice(0, 23) + '…'].join('\n');
  return lines.join('\n');
}

export function nodePresentation(node: GraphNode, degree: number, compact: boolean) {
  const colour = nodeColour(node.type);
  const size = 18 + Math.min(24, Math.sqrt(degree) * 5);
  return { fill: colour.fill, border: colour.line, layer: colour.name,
    width: compact ? size : 176, height: compact ? size : 68,
    displayLabel: compact ? (node.label.length > 32 ? node.label.slice(0, 30) + '…' : node.label) : cardLabel(node.label) };
}
