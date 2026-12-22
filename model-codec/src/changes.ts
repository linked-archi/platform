import type { Quad } from '@rdfjs/types';
import { diffByElement } from '@linked.archi/kernel/model-manager/model-diff.js';
import { snapshotOf } from '@linked.archi/kernel/model-manager/version-history.js';

/**
 * Maximum size of a recorded list of changes, in bytes of JSON, which holds more than 10,000 changed concepts. A
 * larger change, such as a source refresh that replaces most of a model, records no list, and History says that the
 * changes of its version are not recorded (PD-24). The server reads a list of at most this size.
 */
export const MAX_CHANGES_BYTES = 4 * 1024 * 1024;

/**
 * An absolute IRI as N-Triples writes one: a scheme, a colon, and no space, control character or other character
 * that N-Triples escapes in an IRI. The server checks the recorded IRIs with the same pattern.
 */
const ABSOLUTE_IRI = /^[A-Za-z][A-Za-z0-9+.-]*:[^\x00-\x20<>"{}|\\^`]*$/u;

/** One concept's change, as a review and the version published from it record it for History (PD-24). */
export interface RecordedChange {
  subject: string;
  kind: string;
  status: string;
  /** The roles of the graphs that hold the changed lines. History leaves out a change in a graph the reader cannot read. */
  graphs: string[];
  /** For a changed concept: the predicates of the values that changed, were added or were removed. */
  properties?: string[];
  /** For a relationship: its types, and its ends in the later of the two versions that has it. */
  types?: string[];
  source?: string;
  target?: string;
}

/** A list of changes ready to write: its JSON text and the number of changes in it. */
export interface ChangesFile {
  count: number;
  json: string;
}

/** Returns, for each line of a snapshot of [quads], the roles of the graphs that hold it. */
function rolesByLine(quads: readonly Quad[], graphs: Readonly<Record<string, string>>): Map<string, Set<string>> {
  const roles = new Map<string, Set<string>>();
  for (const [role, graph] of Object.entries(graphs)) {
    for (const line of snapshotOf(quads.filter(quad => quad.graph.value === graph))) {
      const known = roles.get(line);
      if (known) known.add(role);
      else roles.set(line, new Set([role]));
    }
  }
  return roles;
}

/**
 * Compares the version a change was made from with the candidate, concept by concept, as the kernel's
 * `diffByElement` compares two versions for review, and returns each change in the form that a version records.
 * The values themselves are left out, because both versions hold them.
 *
 * Only IRIs are recorded. A concept named by a blank node is left out, because its label differs from one reading
 * to the next, and so is a relationship's type or end that is not an IRI.
 */
function recordedChanges(before: readonly Quad[], after: readonly Quad[],
  graphs: Readonly<Record<string, string>>): RecordedChange[] {
  const diff = diffByElement(snapshotOf(before), snapshotOf(after));
  const rolesBefore = rolesByLine(before, graphs);
  const rolesAfter = rolesByLine(after, graphs);
  const iri = (value: string | undefined): value is string => value !== undefined && ABSOLUTE_IRI.test(value);
  return diff.changes.filter(change => iri(change.subject)).map(change => {
    const roles = new Set<string>();
    for (const line of change.lines.added) for (const role of rolesAfter.get(line) ?? []) roles.add(role);
    for (const line of change.lines.removed) for (const role of rolesBefore.get(line) ?? []) roles.add(role);
    // A change whose lines are in no graph of the model is shown only to accounts that read every graph.
    const shown = roles.size > 0 ? [...roles] : Object.keys(graphs);
    // An added or removed concept is shown as such, so only a changed one names what changed in it.
    const properties = change.status === 'changed'
      ? [...new Set([...change.values, ...change.added, ...change.removed].map(value => value.predicate))].filter(iri).sort()
      : [];
    const recorded: RecordedChange = { subject: change.subject, kind: change.kind, status: change.status, graphs: shown.sort() };
    if (properties.length) recorded.properties = properties;
    if (change.kind === 'relationship') {
      const types = [...(diff.about[change.subject]?.types ?? [])].filter(iri).sort();
      if (types.length) recorded.types = types;
      const ends = change.ends;
      if (iri(ends?.source)) recorded.source = ends.source;
      if (iri(ends?.target)) recorded.target = ends.target;
    }
    return recorded;
  });
}

/**
 * Returns what the candidate [after] changes in the version [before] it was made from, as the JSON text that the
 * server reads, with the number of changes. Returns `undefined` when the text would be longer than
 * {@link MAX_CHANGES_BYTES}.
 */
export function recordChanges(before: readonly Quad[], after: readonly Quad[],
  graphs: Readonly<Record<string, string>>): ChangesFile | undefined {
  const changes = recordedChanges(before, after, graphs);
  const json = JSON.stringify(changes);
  return Buffer.byteLength(json, 'utf8') <= MAX_CHANGES_BYTES ? { count: changes.length, json } : undefined;
}
