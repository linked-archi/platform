import { createHash } from 'node:crypto';
import type { Quad } from '@rdfjs/types';
import { readPermittedPermissions } from '@linked.archi/kernel/model-manager/direct-permissions.js';
import {
  mergeSnapshots, settleEditProvenance, settleSharedTriples, shaclCountCheck, type MergeConflict, type MergeSide,
} from '@linked.archi/kernel/model-manager/model-merge.js';
import { typeClosure } from '@linked.archi/kernel/model-manager/model-queries.js';
import { splitTableShapes } from '@linked.archi/kernel/model-manager/relationship-validity.js';
import { parseLine } from '@linked.archi/kernel/model-manager/snapshot-lines.js';
import { snapshotOf } from '@linked.archi/kernel/model-manager/version-history.js';
import { nn } from '@linked.archi/kernel/model-manager/vocabulary.js';
import { NAMESPACES } from '@linked.archi/kernel/rdf-engine/namespaces.js';
import type { ObservableRdfStore } from '@linked.archi/kernel/rdf-engine/observable-store.js';
import { RdfShaclValidator } from '@linked.archi/kernel/rdf-engine/shacl-validator.js';
import { SingleValued } from '@linked.archi/kernel/rdf-engine/single-valued.js';
import { requireInput } from './assets.js';

export type MergeChoice = 'target' | 'source';
export const MAX_MERGE_CHOICE_GROUPS = 128;

const MAX_CONFLICT_BYTES = 40 * 1024;
type ConflictDetail = { kind: string; subject: string; graph: string; predicate?: string };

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
  const details: ConflictDetail[] = [];
  const indexes: number[][] = [];
  let bytes = 0;
  for (const { kind, subjects, predicate } of conflicts) {
    const rows: number[] = [];
    for (const subject of subjects) {
      const exact = predicate ? graphs.get(JSON.stringify([subject, predicate])) : undefined;
      for (const graph of exact ?? graphs.get(subject) ?? []) {
        const detail = { kind, subject, graph, ...(exact && { predicate }) };
        bytes += Buffer.byteLength(JSON.stringify(detail), 'utf8') + 1;
        if (bytes > MAX_CONFLICT_BYTES) return { details, indexes, truncated: true };
        rows.push(details.length);
        details.push(detail);
      }
    }
    indexes.push(rows);
  }
  return { details, indexes, truncated: false };
}

function overlapGroups(conflicts: readonly MergeConflict[]): number[][] {
  const parents = conflicts.map((_, index) => index);
  const byLine = new Map<string, number>();
  function root(index: number): number {
    while (parents[index] !== index) {
      parents[index] = parents[parents[index]!]!;
      index = parents[index]!;
    }
    return index;
  }
  conflicts.forEach((conflict, index) => {
    for (const lines of [conflict.held, conflict.options.ours, conflict.options.theirs]) {
      for (const line of lines) {
        const owner = byLine.get(line);
        if (owner === undefined) byLine.set(line, index);
        else parents[root(index)] = root(owner);
      }
    }
  });
  const groups = new Map<number, number[]>();
  conflicts.forEach((_, index) => {
    const key = root(index);
    const members = groups.get(key) ?? [];
    members.push(index);
    groups.set(key, members);
  });
  return [...groups.values()];
}

function groupEffect(conflicts: readonly MergeConflict[], side: MergeSide) {
  const added = new Set<string>();
  const removed = new Set<string>();
  for (const conflict of conflicts) {
    const chosen = new Set(conflict.options[side]);
    for (const line of conflict.held) if (!chosen.has(line)) removed.add(line);
    for (const line of chosen) added.add(line);
  }
  // Two overlapping kernel choices may disagree about a statement. Refuse that plan instead of using last choice wins.
  if ([...added].some(line => removed.has(line))) return undefined;
  return { added: [...added].sort(), removed };
}

function resolutionPlan(conflicts: MergeConflict[], described: ReturnType<typeof describeConflicts>) {
  if (described.truncated || described.indexes.some(indexes => !indexes.length) ||
      conflicts.some(conflict => !conflict.held.length && !conflict.options.ours.length && !conflict.options.theirs.length))
    return undefined;

  const groupedIndexes = overlapGroups(conflicts);
  if (groupedIndexes.length > MAX_MERGE_CHOICE_GROUPS) return undefined;
  const groups = [];
  let bytes = Buffer.byteLength(JSON.stringify(described.details), 'utf8');
  for (const indexes of groupedIndexes) {
    const members = indexes.map(index => conflicts[index]!);
    const target = groupEffect(members, 'ours');
    const source = groupEffect(members, 'theirs');
    if (!target || !source) return undefined;
    // Check first without serializing an arbitrarily large graph into the bounded metadata response.
    for (const lines of [target.added, source.added]) {
      for (const line of lines) {
        bytes += Buffer.byteLength(line, 'utf8');
        if (bytes > MAX_CONFLICT_BYTES) return undefined;
      }
    }
    const id = createHash('sha256').update(JSON.stringify(members)).digest('hex');
    const preview = { id, conflictIndexes: indexes.flatMap(index => described.indexes[index]!), target: target.added, source: source.added };
    groups.push({ preview, target, source });
  }
  const resolutionGroups = groups.map(group => group.preview);
  if (Buffer.byteLength(JSON.stringify({ conflicts: described.details, resolutionGroups }), 'utf8') > MAX_CONFLICT_BYTES)
    return undefined;
  return { groups, resolutionGroups };
}

/**
 * Keeps or removes the direct triples that two conflicts share. Call it after the choices are applied to `lines`.
 *
 * Two relationships between the same two elements can stand for one direct triple, such as `billing serves portal`. The
 * triple stays while one of the two relationships does. When each of them is in a conflict, only both choices together
 * decide that, so the kernel leaves the triple out of the lines of both conflicts.
 *
 * A triple that is missing in all of the merged `versions` is not added, because a merge adds no statement of its own.
 */
function settleShared(lines: Set<string>, conflicts: readonly MergeConflict[], versions: readonly (readonly string[])[]) {
  if (!conflicts.some(conflict => conflict.shared)) return;
  const pointing = new Map<string, string[]>();
  for (const line of lines) {
    // Skip the lines whose object is not a triple term, because parsing every line of a large model takes long.
    if (!line.endsWith(')>> .')) continue;
    const { o } = parseLine(line);
    pointing.set(o, [...pointing.get(o) ?? [], line]);
  }
  const model = { has: (line: string) => lines.has(line), pointingAt: (term: string) => pointing.get(term) ?? [] };
  for (const conflict of conflicts) {
    const { add, remove } = settleSharedTriples(model, conflict);
    for (const line of remove) lines.delete(line);
    for (const line of add) if (versions.some(version => version.includes(line))) lines.add(line);
  }
}

export function mergeModel(base: Quad[], target: Quad[], source: Quad[], store: ObservableRdfStore, shapes: Quad[],
                           choices?: Readonly<Record<string, MergeChoice>>) {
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
  const versions = [snapshotOf(base), snapshotOf(target), snapshotOf(source)] as const;
  const result = mergeSnapshots(...versions, {
    singleValued: SingleValued.from({
      getQuads: (s, p, o) => store.getQuads(s, p, o).filter(q => q.graph.termType !== 'DefaultGraph'),
    }),
    counts: shaclCountCheck(new RdfShaclValidator(), shacl.kept, store.getQuads(null, nn(NAMESPACES.rdfs + 'subClassOf'), null)),
  });
  requireInput(!result.moved, 'A merge must keep the published model namespace.');
  const described = describeConflicts(result.conflicts, parents);
  const conflicts = described.details;
  requireInput(!result.conflicts.length || conflicts.length > 0, 'The merge conflicts could not be located in the published graphs.');
  const plan = result.conflicts.length ? resolutionPlan(result.conflicts, described) : undefined;
  if (choices !== undefined) {
    requireInput(plan, 'This merge cannot be resolved with a complete set of branch choices.');
    requireInput(Object.keys(choices).length === plan.groups.length &&
      plan.groups.every(({ preview }) => Object.hasOwn(choices, preview.id)),
    'This merge now has other conflicts than its review shows. Start the merge again.');
    const settled = new Set(result.merged);
    for (const group of plan.groups) {
      const effect = group[choices[group.preview.id]!];
      for (const line of effect.removed) settled.delete(line);
      for (const line of effect.added) settled.add(line);
    }
    settleShared(settled, result.conflicts, versions);
    return { text: settleEditProvenance([...settled].sort()).join('\n') + '\n', conflicts: [] };
  }
  return { text: result.merged.join('\n') + '\n', conflicts, resolutionGroups: plan?.resolutionGroups };
}
