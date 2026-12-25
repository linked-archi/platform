import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { dirname, join, resolve } from 'node:path';

const [enginePath, outputPath] = process.argv.slice(2, 4).map(path => resolve(path));
assert.ok(enginePath && outputPath, 'Pass the published Studio engine entry point and the fixture directory');
// The tenant whose workspace publishes the second set: the Workspace delivery run's, unless a run names its own.
const tenant = process.argv[4] ?? 'workspace-oidc';
assert.match(tenant, /^[a-z0-9]+(?:-[a-z0-9]+)*$/);
const require = createRequire(import.meta.url);
// The taxonomy concept a later revision classifies the extension's type under.
const CONCEPT = 'SupportedElements';
const studio = require(enginePath);
const enginePackage = JSON.parse(await readFile(join(dirname(enginePath), 'package.json'), 'utf8'));
// The engine is released with Metamodel Studio, under the same version, and writes the documents as that studio does.
// So this is the version of the studio in the Workspace build that the platform pins, and it moves with that pin.
assert.equal(enginePackage.name, '@linked.archi/metamodel-engine');
assert.equal(enginePackage.version, '0.3.4');

/**
 * The extension, generated with its documents under `baseIri`. A revision of it says what it changes: the
 * documents' `version` and `priorVersion`, the `languageVersion`, the support tier's names or its field renamed
 * (`tierPath`), an optional field for support hours (`hours`), and a taxonomy concept its type is classified
 * under (`concept`).
 */
function generate(baseIri, revision = {}) {
  const project = studio.core.emptyProject();
  Object.assign(project.meta, {
    name: 'ServiceOperations',
    title: 'Service operations',
    slug: 'service-operations',
    prefix: 'ops',
    baseIri,
    version: revision.version ?? '1.0.0',
    ...(revision.priorVersion ? { priorVersion: revision.priorVersion } : {}),
    ...(revision.languageVersion ? { languageVersion: revision.languageVersion } : {}),
    created: '2026-11-26',
    modified: revision.version ? '2026-12-15' : '2026-11-26',
    imports: [{
      prefix: 'am4',
      namespace: 'https://meta.linked.archi/archimate4/onto#',
      base: {
        metamodelIri: 'https://meta.linked.archi/archimate4/metamodel#ArchiMate4',
        version: '4.0',
        ontologyVersionIri: 'https://meta.linked.archi/archimate4/onto/4.0#',
      },
    }],
    assets: { shapes: true, taxonomy: true, notation: true, viewpoints: false },
  });
  if (revision.concept) project.taxonomy.categories.push({
    id: CONCEPT,
    labels: { en: 'Supported elements', fr: 'Éléments pris en charge' },
    definition: 'Elements with defined service support.',
  });
  project.elements.push({
    id: 'SupportedApplication',
    label: 'Supported application',
    labels: { en: 'Supported application', fr: 'Application prise en charge' },
    definition: 'An application with defined service support.',
    parents: ['am4:ApplicationComponent'],
    ...(revision.concept ? { categories: [CONCEPT] } : {}),
    notation: { shape: 'rounded-rectangle', fill: '#bce0de', stroke: '#367873' },
  });
  project.forms = {
    groups: [{ id: 'ServiceSupport', labels: { en: 'Service support', fr: 'Assistance' }, order: 12.5 }],
    nodes: [{
      id: 'SupportedApplicationForm',
      targetClasses: ['SupportedApplication'],
      fields: [{
        path: revision.tierPath ?? 'supportTier',
        names: revision.tierNames ?? { en: 'Support tier', fr: 'Niveau de support' },
        group: 'ServiceSupport',
        order: 7.5,
        datatype: 'xsd:string',
        minCount: 1,
        maxCount: 1,
      }, ...(revision.hours ? [{
        path: 'supportHours',
        names: { en: 'Support hours', fr: 'Heures de support' },
        group: 'ServiceSupport',
        order: 8.5,
        datatype: 'xsd:string',
        maxCount: 1,
      }] : [])],
    }],
  };

  const authored = studio.core.normalize(project);
  assert.deepEqual(studio.lint.lint(authored).filter(issue => issue.level === 'error'), []);
  const generated = studio.generator.generate(authored).filter(document => document.name.endsWith('.ttl'));
  const imported = studio.importer.importTurtle(generated.map(({ name, content }) => ({ name, text: content })));
  const edition = studio.core.baseIdentity(authored);
  assert.deepEqual(imported.identity, edition);
  assert.deepEqual(imported.project.meta.imports.find(item => item.prefix === 'am4')?.base, authored.meta.imports[0].base);

  const ns = studio.core.namespaces(authored);
  const identifiers = {
    manifest: edition.metamodelIri, onto: ns.ops, shapes: ns.opssh, taxonomy: ns.opstax, notation: ns.opsnot,
  };
  assert.deepEqual(generated.map(document => document.kind).sort(), Object.keys(identifiers).sort());
  return {
    documents: generated.map(({ kind, name, content }) => ({ iri: identifiers[kind], name, content })),
    manifestIri: edition.metamodelIri, shapesIri: ns.opssh,
    typeIri: ns.ops + 'SupportedApplication', fieldIri: ns.ops + 'supportTier', hoursIri: ns.ops + 'supportHours',
    conceptIri: ns.opstax + CONCEPT,
  };
}

// Keep the canonical Shop rendering/provenance and use the extension in its own semantic statement.
const shop = await readFile(new URL('../contracts/qualification/branch-interop/shop.trig', import.meta.url), 'utf8');
const declared = 'arch:modelConformsToMetamodel am4mm:ArchiMate4';
const payment = 'm:payments a am4:ApplicationComponent;';
assert.equal(shop.split(declared).length, 2);
assert.equal(shop.split(payment).length, 2);
const modelOn = ({ manifestIri, typeIri, fieldIri }) => shop
  .replace(declared, `${declared}, <${manifestIri}>`)
  .replace(payment, `${payment}\n    a <${typeIri}>;\n    <${fieldIri}> "Standard";`);

// At an address of its author's: an operator seals these documents as a bundle of the model codec's directory.
const sealed = generate('https://qualification.example.org/studio/operations/1.0.0/');
const bundleId = 'studio-operations-v1';
const bundles = join(outputPath, 'bundles');
await mkdir(bundles, { recursive: true });
const documents = [];
for (const { iri, name, content } of sealed.documents) {
  const sha256 = createHash('sha256').update(content).digest('hex');
  await writeFile(join(bundles, name), content);
  documents.push({ iri, path: name, sha256 });
}
await writeFile(join(bundles, bundleId + '.json'), JSON.stringify({ documents }, null, 2) + '\n');
await writeFile(join(outputPath, 'studio-shop.trig'), modelOn(sealed));

// At the address an installation has for the sets of one workspace: an administrator publishes these documents.
// The tenant and the workspace are those of the run that publishes them in Workspace's Administration.
const publication = { origin: 'https://platform.qualification.example.org', tenant, workspace: 'architecture' };
const namespace = `${publication.origin}/meta/${publication.tenant}/${publication.workspace}/operations/1.0.0/`;
const published = generate(namespace);
assert.deepEqual(published.documents.map(document => document.name), sealed.documents.map(document => document.name));
assert.ok(published.documents.every(document => document.iri.startsWith(namespace)));
await mkdir(join(outputPath, 'published'), { recursive: true });
for (const { name, content } of published.documents) await writeFile(join(outputPath, 'published', name), content);
await writeFile(join(outputPath, 'published-shop.trig'), modelOn(published));

// Revisions of the published set under its address, the extension's language version. The later one relabels the
// support tier, adds an optional field and classifies the type under a taxonomy concept, with the documents' next
// version. The others are not revisions the platform takes: a field renamed, a document changed under the version
// it had, another language version, and, after the later one, its concept dropped.
const later = { version: '1.1.0', priorVersion: `${namespace}onto/1.0.0#`, hours: true, concept: true,
  tierNames: { en: 'Support level', fr: 'Niveau de support' } };
const revisions = {
  later: generate(namespace, later),
  renamed: generate(namespace, { version: '1.2.0', tierPath: 'supportGrade' }),
  sameVersion: generate(namespace, { hours: true }),
  language: generate(namespace, { version: '1.3.0', languageVersion: '2.0' }),
  unclassified: generate(namespace, { ...later, version: '1.2.0', priorVersion: `${namespace}onto/1.1.0#`, concept: false }),
};
// The Workspace delivery qualification publishes the later revision as revision 2, opens it in the studio and
// expects "Nothing has changed since revision 2." The studio says that only when importing the documents and
// generating them again gives them back byte for byte. That needs the studio's wording of its own descriptions,
// which the engine of the same version has (PD-25), and the project's parts made in the order that the studio's
// import gives them.
const reopened = studio.importer.roundTrip(
  revisions.later.documents.map(({ name, content }) => ({ name, text: content })));
assert.deepEqual(reopened.files.map(file => file.content).sort(),
  revisions.later.documents.map(document => document.content).sort());
for (const [name, revision] of Object.entries(revisions)) {
  assert.deepEqual(revision.documents.map(document => document.name), published.documents.map(document => document.name));
  await mkdir(join(outputPath, `published-${name}`), { recursive: true });
  for (const { name: file, content } of revision.documents) await writeFile(join(outputPath, `published-${name}`, file), content);
}

await writeFile(join(outputPath, 'studio-qualification.json'), JSON.stringify({
  bundleId, manifestIri: sealed.manifestIri, typeIri: sealed.typeIri, fieldIri: sealed.fieldIri,
  shapesPath: documents.find(document => document.iri === sealed.shapesIri).path,
  publication: {
    ...publication, namespace, model: 'published-shop.trig',
    manifestIri: published.manifestIri, shapesIri: published.shapesIri,
    typeIri: published.typeIri, fieldIri: published.fieldIri, hoursIri: revisions.later.hoursIri,
    conceptIri: revisions.later.conceptIri,
    documents: published.documents.map(({ iri, name }) => ({ iri, name })),
    revisions: Object.fromEntries(Object.keys(revisions).map(name => [name, `published-${name}`])),
  },
}, null, 2) + '\n');
