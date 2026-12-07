import type { Quad } from '@rdfjs/types';
import { readPermittedPermissions } from '@linked.archi/kernel/model-manager/direct-permissions.js';
import { mergeSnapshots, shaclCountCheck, type MergeConflict } from '@linked.archi/kernel/model-manager/model-merge.js';
import { typeClosure } from '@linked.archi/kernel/model-manager/model-queries.js';
import { splitTableShapes } from '@linked.archi/kernel/model-manager/relationship-validity.js';
import { snapshotOf } from '@linked.archi/kernel/model-manager/version-history.js';
import { nn } from '@linked.archi/kernel/model-manager/vocabulary.js';
import { NAMESPACES } from '@linked.archi/kernel/rdf-engine/namespaces.js';
import type { ObservableRdfStore } from '@linked.archi/kernel/rdf-engine/observable-store.js';
import { RdfShaclValidator } from '@linked.archi/kernel/rdf-engine/shacl-validator.js';
import { SingleValued } from '@linked.archi/kernel/rdf-engine/single-valued.js';
import { requireInput } from './assets.js';

function describeConflicts(conflicts: MergeConflict[], parents: readonly Quad[][]) {
  const subjects = new Set(conflicts.flatMap(conflict => conflict.subjects));
  const graphs = new Map<string, Set<string>>();
  function record(key: string, graph: string) {
    const entries = graphs.get(key) ?? new Set<string>();
    entries.add(graph);
    graphs.set(key, entries);
  }
  for (const quads of parents) {
    for (const quad of quads) {
      if (quad.subject.termType !== 'NamedNode' || !subjects.has(quad.subject.value)) continue;
      record(quad.subject.value, quad.graph.value);
      record(JSON.stringify([quad.subject.value, quad.predicate.value]), quad.graph.value);
    }
  }
  const details: Array<{ kind: string; subject: string; graph: string; predicate?: string }> = [];
  let bytes = 0;
  for (const { kind, subjects, predicate } of conflicts) {
    for (const subject of subjects) {
      const exact = predicate ? graphs.get(JSON.stringify([subject, predicate])) : undefined;
      for (const graph of exact ?? graphs.get(subject) ?? []) {
        const detail = { kind, subject, graph, ...(exact && { predicate }) };
        bytes += Buffer.byteLength(JSON.stringify(detail), 'utf8') + 1;
        if (bytes > 40 * 1024) return details;
        details.push(detail);
      }
    }
  }
  return details;
}

export function mergeModel(base: Quad[], target: Quad[], source: Quad[], store: ObservableRdfStore, shapes: Quad[]) {
  // Use the target version's sealed metamodel for the same constraints as la-gram's Git driver.
  const tables = readPermittedPermissions(store);
  const forms = new Map<string, string>();
  const hierarchy = typeClosure(store);
  for (const q of store.getQuads(null, nn(NAMESPACES.arch + 'unqualifiedForm'), null)) {
    if (q.subject.termType === 'NamedNode' && q.object.termType === 'NamedNode') forms.set(q.subject.value, q.object.value);
  }
  const relationship = NAMESPACES.arch + 'QualifiedRelationship';
  const shacl = splitTableShapes(shapes, tables, forms, type => hierarchy(type).includes(relationship));
  const parents = [base, target, source];
  const result = mergeSnapshots(snapshotOf(base), snapshotOf(target), snapshotOf(source), {
    singleValued: SingleValued.from({
      getQuads: (s, p, o) => store.getQuads(s, p, o).filter(q => q.graph.termType !== 'DefaultGraph'),
    }),
    counts: shaclCountCheck(new RdfShaclValidator(), shacl.kept, store.getQuads(null, nn(NAMESPACES.rdfs + 'subClassOf'), null)),
  });
  requireInput(!result.moved, 'A merge must keep the published model namespace.');
  const conflicts = describeConflicts(result.conflicts, parents);
  requireInput(!result.conflicts.length || conflicts.length > 0, 'The merge conflicts could not be located in the published graphs.');
  return { text: result.merged.join('\n') + '\n', conflicts };
}
