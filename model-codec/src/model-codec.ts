import { constants, lstatSync, readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import type { Quad, Term } from '@rdfjs/types';
import {
  formatInfo, ModelIO, parseModelText, partitionGraphs,
} from '@linked.archi/kernel/import-export/model-io.js';
import { dereferenceUrl } from '@linked.archi/kernel/metamodel-manager/asset-sources.js';
import { BUNDLED_ASSETS, DEFAULT_METAMODEL, getBundledMetamodel } from '@linked.archi/kernel/metamodel-manager/bundled-assets.js';
import { N3MetamodelLoader } from '@linked.archi/kernel/metamodel-manager/metamodel-loader.js';
import { readPermittedPermissions } from '@linked.archi/kernel/model-manager/direct-permissions.js';
import { readModelNamespace } from '@linked.archi/kernel/model-manager/model-namespace.js';
import { IRI, nn } from '@linked.archi/kernel/model-manager/vocabulary.js';
import { NAMESPACES } from '@linked.archi/kernel/rdf-engine/namespaces.js';
import { ObservableRdfStore } from '@linked.archi/kernel/rdf-engine/observable-store.js';
import { OxigraphRdfStore } from '@linked.archi/kernel/rdf-engine/rdf-store.js';
import { predicatesNamedBy, sparqlConstraintsOf } from '@linked.archi/kernel/rdf-engine/sparql-constraints.js';
import { encodeQuads } from '@linked.archi/kernel/rdf-engine/term-codec.js';
import { N3TtlParser } from '@linked.archi/kernel/rdf-engine/ttl-parser.js';
import { ValidationEngine } from '@linked.archi/kernel/rdf-engine/validation-engine.js';
import { recordChanges } from './changes.js';
import { MAX_MERGE_CHOICE_GROUPS, mergeModel, type MergeChoice } from './merge.js';
import { modelNames } from './names.js';
import {
  BUNDLE_ID, DEFAULT_BUNDLE, InputError, SHA256, bundledSets, decodeUtf8, isRecord, openAssetBundle, requireInput,
  type SealedDocuments,
} from './assets.js';

type Format = 'turtle' | 'trig';
const MAX_RDF_BYTES = 64 * 1024 * 1024;
const MAX_QUADS = 500_000;
const absoluteIri = /^[A-Za-z][A-Za-z0-9+.-]*:[^\s]*$/u;
const requiredCore = new Set(['coreOntology', 'coreVisOntology', 'coreShapes']);
const ARCH_METAMODEL = NAMESPACES.arch + 'Metamodel';
const MAX_SET_METAMODELS = 16;

interface Request {
  input: string;
  output: string;
  inputFormat: Format;
  outputFormat: Format;
  bundleId: string;
  bundleDirectory?: string;
  expectedBundleSha256?: string;
  validate: boolean;
  reportValidation: boolean;
  baseline?: string;
  /**
   * The file to write the candidate's changes to, concept by concept, against the baseline, for History (PD-24).
   * The answer gives the number of changes written. Nothing is written when the list would be too long to keep.
   */
  changes?: string;
  /** The edit puts the model on the named bundle: it adds the metamodels the bundle describes to those of the baseline. */
  adoption: boolean;
  merge?: { base: string; source: string; choices?: Readonly<Record<string, MergeChoice>> };
}

/** A sealed bundle to check before it is stored, with no model. */
interface Inspection {
  inspect: true;
  bundleId: string;
  bundleDirectory: string;
}

/** Which bundled set this installation has, and which earlier ones it reads a version of. */
interface Description {
  describe: true;
}

function readInputFile(path: string, limit: number, description: string): string {
  let bytes: Buffer;
  try {
    const info = lstatSync(path);
    requireInput(info.isFile() && info.size <= limit, `${description} is not a regular file or is too large.`);
    bytes = readFileSync(path, { flag: constants.O_RDONLY | constants.O_NOFOLLOW });
  } catch (error) {
    if (error instanceof InputError) throw error;
    throw new InputError(`${description} could not be read.`);
  }
  requireInput(bytes.length <= limit, `${description} is too large.`);
  return decodeUtf8(bytes, description);
}

function readRequest(path: string): Request | Inspection | Description {
  let value: unknown;
  try {
    value = JSON.parse(readInputFile(path, 64 * 1024, 'The codec request'));
  } catch (error) {
    if (error instanceof InputError) throw error;
    throw new InputError('The codec request is not valid JSON.');
  }
  requireInput(isRecord(value), 'The codec request must be a JSON object.');
  if (value.describe !== undefined) {
    requireInput(value.describe === true && Object.keys(value).length === 1, 'A description takes no other member.');
    return { describe: true };
  }
  if (value.inspect !== undefined) {
    const { inspect, bundleId: id, bundleDirectory: directory, ...other } = value;
    requireInput(inspect === true && typeof id === 'string' && BUNDLE_ID.test(id) && id !== DEFAULT_BUNDLE &&
      typeof directory === 'string' && Object.keys(other).length === 0,
      'An inspection names a sealed metamodel bundle and its directory.');
    return { inspect: true, bundleId: id, bundleDirectory: directory };
  }
  const { input, output, inputFormat, outputFormat, bundleId = DEFAULT_BUNDLE, bundleDirectory, expectedBundleSha256,
    validate, reportValidation = false, baseline, changes, adoption = false, merge } = value;
  requireInput(typeof input === 'string' && input.length > 0 && typeof output === 'string' && output.length > 0 &&
    resolve(input) !== resolve(output), 'Distinct codec input and output file paths are required.');
  requireInput((inputFormat === 'turtle' || inputFormat === 'trig') && (outputFormat === 'turtle' || outputFormat === 'trig'),
    'Only Turtle and TriG model formats are supported.');
  requireInput(typeof bundleId === 'string' && BUNDLE_ID.test(bundleId) &&
    (bundleDirectory == null || typeof bundleDirectory === 'string') &&
    (expectedBundleSha256 == null || (typeof expectedBundleSha256 === 'string' && SHA256.test(expectedBundleSha256))) &&
    typeof validate === 'boolean' && typeof reportValidation === 'boolean' &&
    (!reportValidation || (validate && inputFormat === 'trig' && outputFormat === 'trig')) &&
    (baseline == null || (typeof baseline === 'string' && reportValidation)),
    'The metamodel bundle or validation option is invalid.');
  requireInput(typeof adoption === 'boolean' && (!adoption || (typeof baseline === 'string' && bundleId !== DEFAULT_BUNDLE)),
    'An adoption names a sealed metamodel bundle and the version it changes.');
  requireInput(changes == null || (typeof changes === 'string' && changes.length > 0 && typeof baseline === 'string' &&
    resolve(changes) !== resolve(input) && resolve(changes) !== resolve(output)),
    'A list of changes needs a baseline and a file path of its own.');
  requireInput(merge == null || (isRecord(merge) && typeof merge.base === 'string' && typeof merge.source === 'string' &&
    inputFormat === 'trig' && outputFormat === 'trig' && !validate && baseline == null),
    'A model merge requires three TriG inputs.');
  const choices = merge?.choices;
  if (choices !== undefined) {
    requireInput(isRecord(choices), 'Merge choices must be a record of conflict groups and sides.');
    const entries = Object.entries(choices);
    requireInput(entries.length > 0 && entries.length <= MAX_MERGE_CHOICE_GROUPS &&
      entries.every(([id, side]) => SHA256.test(id) && (side === 'target' || side === 'source')),
      'Merge choices must identify up to 128 conflict groups and select their target or source side.');
  }
  return { input, output, inputFormat, outputFormat, bundleId, bundleDirectory: bundleDirectory ?? undefined,
    expectedBundleSha256: expectedBundleSha256 ?? undefined, validate, reportValidation, baseline: baseline ?? undefined,
    changes: changes ?? undefined, adoption,
    merge: merge == null ? undefined : { base: merge.base, source: merge.source,
      choices: choices as Readonly<Record<string, MergeChoice>> | undefined } };
}

function checkTerm(term: Term): void {
  requireInput(term.termType !== 'BlankNode', 'A published model must use stable RDF terms, including inside triple terms.');
  if (term.termType === 'NamedNode') requireInput(absoluteIri.test(term.value), 'A model contains a relative IRI.');
  if (term.termType === 'Quad') {
    checkTerm(term.subject);
    checkTerm(term.predicate);
    checkTerm(term.object);
    checkTerm(term.graph);
  }
}

function parse(text: string, format: Format | 'ntriples'): Quad[] {
  let quads: Quad[];
  try {
    quads = parseModelText(text, format === 'ntriples' ? 'application/n-triples' : formatInfo(format).mediaType);
  } catch {
    throw new InputError(`The model is not valid ${format === 'ntriples' ? 'N-Triples' : format === 'trig' ? 'TriG' : 'Turtle'}.`);
  }
  requireInput(quads.length <= MAX_QUADS, 'The RDF statement limit was exceeded.');
  for (const quad of quads) checkTerm(quad);
  return quads;
}

function identify(quads: readonly Quad[]): string {
  const subjects = new Set(quads.filter(q => q.predicate.value === IRI.rdfType && q.object.value === IRI.Model &&
    q.object.termType === 'NamedNode' && q.subject.termType === 'NamedNode').map(q => q.subject.value));
  requireInput(subjects.size === 1, 'A published document must identify exactly one Linked.Archi model.');
  return [...subjects][0]!;
}

function termIdentity(term: Term): unknown {
  if (term.termType === 'Quad') return ['Quad', termIdentity(term.subject), termIdentity(term.predicate),
    termIdentity(term.object), termIdentity(term.graph)];
  if (term.termType === 'Literal') return ['Literal', term.value, term.datatype.value, term.language,
    (term as { direction?: string }).direction ?? ''];
  return [term.termType, term.value];
}

function tripleIdentity(quad: Quad): string {
  return JSON.stringify([termIdentity(quad.subject), termIdentity(quad.predicate), termIdentity(quad.object)]);
}

function sameQuads(before: readonly Quad[], after: readonly Quad[], withGraphs: boolean, message: string): void {
  const keys = (quads: readonly Quad[]) => new Set(quads.map(q => JSON.stringify([
    termIdentity(q.subject), termIdentity(q.predicate), termIdentity(q.object), ...(withGraphs ? [termIdentity(q.graph)] : []),
  ])));
  const left = keys(before);
  const right = keys(after);
  requireInput(left.size === right.size && [...left].every(key => right.has(key)), message);
}

function declaredMetamodels(quads: readonly Quad[], modelIri: string): Set<string> {
  const declared = new Set<string>();
  for (const quad of quads) {
    if (quad.subject.value !== modelIri ||
      (quad.predicate.value !== IRI.modelConformsToMetamodel && quad.predicate.value !== IRI.legacyConformsToMetamodel)) continue;
    requireInput(quad.object.termType === 'NamedNode', 'Declared metamodels must be identified by IRI.');
    declared.add(quad.object.value);
  }
  if (!declared.size) declared.add(DEFAULT_METAMODEL.metamodelIri);
  return declared;
}

/** A bundled metamodel is one metamodel under each IRI that names it. */
const metamodelIdentity = (iri: string) => getBundledMetamodel(iri)?.metamodelIri ?? iri;

function sameMetamodels(left: Set<string>, right: Set<string>): boolean {
  const expected = new Set([...left].map(metamodelIdentity));
  const actual = new Set([...right].map(metamodelIdentity));
  return expected.size === actual.size && [...expected].every(iri => actual.has(iri));
}

/** Whether every metamodel of [part] is one of [whole]. */
function withinMetamodels(part: Set<string>, whole: Set<string>): boolean {
  const known = new Set([...whole].map(metamodelIdentity));
  return [...part].every(iri => known.has(metamodelIdentity(iri)));
}

/**
 * The metamodels the documents of a sealed set describe: the subjects typed `arch:Metamodel`, each in the
 * document its own IRI is read from.
 */
function describedMetamodels(documents: SealedDocuments): Set<string> {
  const parser = new N3TtlParser();
  const manifests = new Set<string>();
  for (const [key, document] of documents) {
    requireInput(document.format === 'text/turtle', `The metamodel document ${document.location} is not a Turtle document.`);
    const parsed = parser.parse(document.text);
    requireInput(parsed.ok, `The metamodel document ${document.location} is not valid Turtle.`);
    requireInput(parsed.quads.length <= MAX_QUADS, 'The RDF statement limit was exceeded.');
    for (const quad of parsed.quads) {
      if (quad.predicate.value !== IRI.rdfType || quad.object.value !== ARCH_METAMODEL) continue;
      requireInput(quad.subject.termType === 'NamedNode' && dereferenceUrl(quad.subject.value) === key,
        `The metamodel document ${document.location} describes a metamodel under another address.`);
      manifests.add(quad.subject.value);
    }
  }
  requireInput(manifests.size > 0, 'The set has no metamodel manifest.');
  requireInput(manifests.size <= MAX_SET_METAMODELS, `A set describes at most ${MAX_SET_METAMODELS} metamodels.`);
  return manifests;
}

function checkMergedGraphs(merged: readonly Quad[], parents: readonly Quad[][]) {
  const assignments = parents.map(quads => new Map(quads.map(q => [tripleIdentity(q), q.graph.value])));
  for (const quad of merged) {
    const key = tripleIdentity(quad);
    const before = assignments[0]!.get(key);
    const sides = [assignments[1]!.get(key), assignments[2]!.get(key)];
    const changes = new Set(sides.filter(graph => graph !== undefined && graph !== before));
    const expected = changes.size ? [...changes][0] : before;
    requireInput(changes.size <= 1 && quad.graph.value === expected,
      'The merge would change a model graph beyond the input changes.');
  }
}

/** A blocking finding about a term of the model, in the form the validation report gives its findings. */
interface TermFinding { readonly message: string; readonly focusNode: string }

/**
 * The terms of a sealed set that the model names and the pinned documents do not. A set answers for its own
 * addresses: an IRI whose address is that of one of its documents is a term of the set, defined when one of its
 * documents names it (a form names a field by its path alone). So a model on an earlier revision of a set does
 * not use a type or a field that only a later revision defines.
 */
function undefinedTerms(model: readonly Quad[], documents: SealedDocuments): TermFinding[] {
  let named: Set<string> | undefined;
  const namedBySet = () => {
    if (!named) {
      named = new Set<string>();
      const add = (term: Term): void => {
        if (term.termType === 'Quad') [term.subject, term.predicate, term.object].forEach(add);
        else if (term.termType === 'NamedNode') named!.add(term.value);
      };
      for (const document of documents.values()) {
        let quads: Quad[];
        try {
          quads = parseModelText(document.text, document.format);
        } catch {
          throw new InputError(`The metamodel document ${document.location} could not be read.`);
        }
        for (const quad of quads) [quad.subject, quad.predicate, quad.object].forEach(add);
      }
    }
    return named;
  };
  const found = new Map<string, string>();
  const visit = (term: Term, focus: string): void => {
    if (term.termType === 'Quad') {
      visit(term.subject, focus);
      visit(term.predicate, focus);
      visit(term.object, focus);
      return;
    }
    if (term.termType !== 'NamedNode' || found.has(term.value)) return;
    if (documents.has(dereferenceUrl(term.value)) && !namedBySet().has(term.value)) found.set(term.value, focus);
  };
  for (const quad of model) {
    visit(quad.subject, quad.subject.value);
    visit(quad.predicate, quad.subject.value);
    visit(quad.object, quad.subject.value);
  }
  return [...found].sort(([a], [b]) => a.localeCompare(b)).map(([iri, focusNode]) => ({
    message: `The metamodel set this version is pinned to does not define ${iri}.`, focusNode,
  }));
}

function checkValidation(store: ObservableRdfStore, io: ModelIO, graphIris: Set<string>, report: boolean,
  terms: readonly TermFinding[] = []) {
  const model = io.modelQuads();
  // An edit supplies data to validate. Only sealed documents supply rules and
  // relationship tables. ModelIO keeps the input model in the default graph.
  if (report) store.removeQuads(model);
  const shapes = [...graphIris].flatMap(graph => store.getQuads(null, null, null, nn(graph)));
  requireInput(shapes.length > 0, 'No pinned SHACL shapes are available for this model.');
  const rdfType = NAMESPACES.rdf + 'type';
  const subclassOf = NAMESPACES.rdfs + 'subClassOf';
  const read = new Set(sparqlConstraintsOf(shapes).constraints.flatMap(predicatesNamedBy));
  read.delete(rdfType);
  read.delete(subclassOf);
  const assetQuads = (predicate: string) => store.getQuads(null, nn(predicate), null).filter(q => q.graph.termType !== 'DefaultGraph');
  const forms: Array<[string, string]> = store.getQuads(null, nn(NAMESPACES.arch + 'unqualifiedForm'), null)
    .filter(q => q.subject.termType === 'NamedNode' && q.object.termType === 'NamedNode')
    .map(q => [q.subject.value, q.object.value]);
  const tables = readPermittedPermissions(store);
  const engine = new ValidationEngine();
  engine.setup({
    shapes: encodeQuads(shapes),
    hierarchy: encodeQuads(store.getQuads(null, nn(subclassOf), null)),
    outsideTypes: encodeQuads(assetQuads(rdfType)),
    unqualifiedForms: forms,
    tables: tables.size > 0 ? tables.toPlain() : null,
    sparqlContext: encodeQuads([...read].flatMap(assetQuads)),
  });
  engine.load(encodeQuads(model));
  // Match la-gram-git publication policy. SHACL-SPARQL findings are advisory.
  const results = engine.validate().results;
  const advisory = (result: typeof results[number]) =>
    result.sourceShape && result.sourceConstraintComponent === NAMESPACES.sh + 'SPARQLConstraintComponent';
  const failure = results.find(result => !result.sourceShape || (result.severity === 'Violation' && !advisory(result)));
  if (!report) {
    if (terms.length) throw new InputError(`Model validation failed: ${terms[0]!.message}`);
    if (failure) throw new InputError(`Model validation failed: ${failure.message}`);
    return undefined;
  }
  // A term the pinned set does not define blocks the change as a violation does. The server reads at most ten such
  // findings and 41 results (CanonicalModelCodec): a change to these bounds changes it too.
  const termFindings = terms.slice(0, 10).map(({ message, focusNode }) => ({
    severity: 'Violation', message: message.slice(0, 1024), ...(focusNode.length <= 2048 && { focusNode }),
  }));
  // Keep the blocking finding visible even if the bounded report omits later results.
  const findings = [...termFindings, ...[failure, ...results.slice(0, 40).filter(result => result !== failure)].flatMap(result => {
    if (!result) return [];
    return [{
      severity: result.severity,
      message: result.message.slice(0, 1024),
      ...(result.focusNode && result.focusNode.length <= 2048 && { focusNode: result.focusNode }),
      ...(result.resultPath && result.resultPath.length <= 2048 && { resultPath: result.resultPath }),
      ...(result.sourceShape && result.sourceShape.length <= 2048 && { sourceShape: result.sourceShape }),
      ...(advisory(result) && { advisory: 'true' }),
    }];
  })];
  let bytes = 0;
  return { blocked: failure !== undefined || termFindings.length > 0, findings: findings.filter(finding => {
    bytes += Buffer.byteLength(JSON.stringify(finding), 'utf8') + 1;
    return bytes <= 40 * 1024;
  }) };
}

function loadCore(core: Partial<Record<string, string[]>>): void {
  for (const asset of BUNDLED_ASSETS) {
    if (requiredCore.has(asset.role)) requireInput(core[asset.role]?.includes(asset.ontologyIri),
      'The pinned bundle could not load a required core document.');
  }
}

/**
 * Checks a sealed metamodel set before it is stored. The kernel is the contract of a generated set: every
 * metamodel a document of the set describes loads through the kernel, with the bundled assets beside it,
 * and every document of the set is one of those a manifest names. Answers the pin a version would carry.
 */
async function inspect(request: Inspection) {
  const { source, pin, bundled, documents } = openAssetBundle(request.bundleId, request.bundleDirectory);
  requireInput(documents, 'An inspection requires a sealed metamodel bundle.');
  const manifests = describedMetamodels(documents);

  const rdfStore = await OxigraphRdfStore.create();
  try {
    const loader = new N3MetamodelLoader(new N3TtlParser(), new ObservableRdfStore(rdfStore), source);
    loadCore(await loader.loadCoreAssets());
    const named = new Set<string>();
    const metamodels = [];
    for (const iri of [...manifests].sort()) {
      const loaded = await loader.loadMetamodelByIri(iri).catch(() => {
        throw new InputError(`The set could not load its metamodel ${iri}.`);
      });
      requireInput(loaded.metamodelIri === iri, `The manifest of ${iri} describes a different metamodel.`);
      const failed = loaded.assets.find(asset => asset.outcome === 'error' || asset.outcome === 'unavailable');
      requireInput(!failed, `The metamodel ${iri} names a document that could not be loaded: ${failed?.documentIri}.`);
      named.add(dereferenceUrl(iri));
      for (const asset of loaded.assets) named.add(dereferenceUrl(asset.documentIri));
      metamodels.push({ iri, name: loaded.info.name.slice(0, 200), version: loaded.info.version.slice(0, 64) });
    }
    const unnamed = [...documents].find(([key]) => !named.has(key));
    requireInput(!unnamed, `No metamodel of the set names the document ${unnamed?.[1].location}.`);
    return { assetBundle: pin, bundledAssetsSha256: bundled, metamodels };
  } finally {
    rdfStore.dispose();
  }
}

async function convert(request: Request) {
  const text = readInputFile(request.input, MAX_RDF_BYTES, 'The model');
  const input = parse(text, request.inputFormat);
  const modelIri = identify(input);
  const { source, pin, bundled, documents } = openAssetBundle(request.bundleId, request.bundleDirectory, request.expectedBundleSha256);
  const rdfStore = await OxigraphRdfStore.create();
  try {
    const store = new ObservableRdfStore(rdfStore);
    const io = new ModelIO(store);
    io.load(text, formatInfo(request.inputFormat).mediaType);
    const graphs = partitionGraphs(readModelNamespace(store, modelIri).namespace);
    const allowed = new Set(Object.values(graphs));
    requireInput([...allowed].every(iri => absoluteIri.test(iri)), 'The model namespace must be absolute.');
    requireInput(input.every(q => request.inputFormat === 'trig'
      ? q.graph.termType === 'NamedNode' && allowed.has(q.graph.value)
      : q.graph.termType === 'DefaultGraph'), 'The input has a graph outside the permitted model partitions.');

    const loader = new N3MetamodelLoader(new N3TtlParser(), store, source);
    const core = await loader.loadCoreAssets();
    loadCore(core);
    const declared = declaredMetamodels(input, modelIri);
    const baseline = request.baseline ? parse(readInputFile(request.baseline, MAX_RDF_BYTES, 'The edit baseline'), 'trig') : undefined;
    if (baseline) {
      const before = identify(baseline) === modelIri ? declaredMetamodels(baseline, modelIri) : undefined;
      if (request.adoption) {
        // An adoption is the one edit that changes what a model declares: it adds the metamodels of the set
        // it names, all of them, to those the version declares. The loop below loads each from that set.
        requireInput(before && documents, 'An adoption must keep the published model and name a sealed metamodel bundle.');
        const adopted = describedMetamodels(documents);
        requireInput(![...adopted].some(iri => withinMetamodels(new Set([iri]), before)),
          'The model declares a metamodel of this set already.');
        requireInput(sameMetamodels(new Set([...before, ...adopted]), declared),
          'An adoption declares the metamodels the version declares and every metamodel of the set, and no other.');
      } else {
        requireInput(before && sameMetamodels(before, declared),
          'An edit must keep the published model and its declared metamodel.');
      }
    }
    const shapeGraphs = new Set(core.coreShapes ?? []);
    for (const iri of declared) {
      const loaded = await loader.loadMetamodelByIri(iri).catch(() => {
        throw new InputError(`The pinned bundle could not load declared metamodel ${iri}.`);
      });
      const expected = getBundledMetamodel(iri)?.metamodelIri ?? (iri.includes('#') && !iri.endsWith('#') ? iri : undefined);
      requireInput(!expected || loaded.metamodelIri === expected, 'The pinned manifest describes a different metamodel.');
      const missing = loaded.assets.find(asset => asset.outcome === 'error' || asset.outcome === 'unavailable');
      requireInput(!missing, `The pinned bundle could not load a required metamodel document for ${iri}.`);
      for (const graph of loaded.graphsByRole.shapes ?? []) shapeGraphs.add(graph);
    }

    let trig = io.serialize(modelIri, { format: 'trig' });
    let normalized = parse(trig, 'trig');
    requireInput(identify(normalized) === modelIri && normalized.some(q => q.subject.value === modelIri &&
      q.predicate.value === IRI.rdfType && q.object.value === IRI.Model && q.graph.value === graphs.model),
    'Canonical serialization would change the model identity.');
    sameQuads(input, normalized, request.inputFormat === 'trig', 'Canonical serialization would change RDF terms or model graph membership.');
    if (request.merge) {
      const readParent = (path: string) => {
        const text = readInputFile(path, MAX_RDF_BYTES, 'A merge revision');
        const quads = parse(text, 'trig');
        // The target decides the metamodels. A revision from before the target adopted a set declares fewer.
        requireInput(identify(quads) === modelIri && withinMetamodels(declaredMetamodels(quads, modelIri), declared),
          'Merging requires the same model and no metamodel the target does not declare.');
        io.load(text, formatInfo('trig').mediaType);
        const canonical = parse(io.serialize(modelIri, { format: 'trig' }), 'trig');
        sameQuads(quads, canonical, true, 'A merge revision would change by canonical serialization.');
        requireInput(quads.every(q => q.graph.termType === 'NamedNode' && allowed.has(q.graph.value)),
          'Merging requires the same named graphs.');
        return quads;
      };
      const base = readParent(request.merge.base);
      const source = readParent(request.merge.source);
      store.removeQuads(io.modelQuads());
      const shapes = [...shapeGraphs].flatMap(graph => store.getQuads(null, null, null, nn(graph)));
      const merged = mergeModel(base, input, source, store, shapes, request.merge.choices);
      if (merged.conflicts.length) {
        return { modelIri, assetBundle: pin, bundledAssetsSha256: bundled, graphs, conflicts: merged.conflicts,
          resolutionGroups: merged.resolutionGroups };
      }
      const mergedTriples = parse(merged.text, 'ntriples');
      requireInput(identify(mergedTriples) === modelIri &&
        sameMetamodels(declaredMetamodels(mergedTriples, modelIri), declared), 'The merge would change the model or metamodel.');
      io.load(merged.text, 'application/n-triples');
      trig = io.serialize(modelIri, { format: 'trig' });
      normalized = parse(trig, 'trig');
      sameQuads(mergedTriples, normalized, false, 'Canonical serialization would change the merged RDF terms.');
      checkMergedGraphs(normalized, [base, input, source]);
    }
    // The names go into the record of the version that is made from this model, so that the list of models can show
    // them (PD-27). They are read here because the validation takes the model out of the store.
    const names = request.validate
      ? modelNames(store, modelIri, normalized.filter(quad => quad.graph.value === graphs.model)) : undefined;
    // A model on a set of its own uses the terms of the revision it is pinned to, and no later one's.
    const terms = request.validate && documents ? undefinedTerms(normalized, documents) : [];
    const validation = request.validate ? checkValidation(store, io, shapeGraphs, request.reportValidation, terms) : undefined;
    // What the candidate changes in the version it was made from, so that History can list it (PD-24). A list too
    // long to keep is not written, and the answer then gives no number of changes.
    const changes = request.changes && baseline ? recordChanges(baseline, normalized, graphs) : undefined;
    if (request.changes && changes) {
      writeFileSync(request.changes, changes.json,
        { encoding: 'utf8', flag: constants.O_WRONLY | constants.O_CREAT | constants.O_TRUNC | constants.O_NOFOLLOW });
    }

    const output = request.outputFormat === 'trig' ? trig : io.serialize(modelIri, { format: 'turtle' });
    if (request.outputFormat === 'turtle') sameQuads(normalized, parse(output, 'turtle'), false, 'Turtle serialization would change RDF terms.');
    requireInput(Buffer.byteLength(output, 'utf8') <= MAX_RDF_BYTES, 'The canonical RDF exceeds the size limit.');
    writeFileSync(request.output, output, { encoding: 'utf8', flag: constants.O_WRONLY | constants.O_CREAT | constants.O_TRUNC | constants.O_NOFOLLOW });
    return { modelIri, assetBundle: pin, bundledAssetsSha256: bundled, graphs, ...(names && { names }),
      ...(validation && { validation }), ...(changes && { changes: changes.count }) };
  } finally {
    rdfStore.dispose();
  }
}

async function main() {
  requireInput(process.argv.length === 3, 'Pass the path to one codec request JSON file.');
  const request = readRequest(process.argv[2]!);
  const result = 'describe' in request ? bundledSets()
    : 'inspect' in request ? await inspect(request) : await convert(request);
  process.stdout.write(JSON.stringify(result) + '\n');
}

main().catch(error => {
  if (error instanceof InputError) {
    process.stdout.write(JSON.stringify({ error: error.message.slice(0, 1000) }) + '\n');
    process.exitCode = 2;
  } else {
    process.stderr.write('The model codec could not complete its operation.\n');
    process.exitCode = 1;
  }
});
