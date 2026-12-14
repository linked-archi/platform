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
const studio = require(enginePath);
const enginePackage = JSON.parse(await readFile(join(dirname(enginePath), 'package.json'), 'utf8'));
assert.equal(enginePackage.name, '@linked.archi/metamodel-engine');
assert.equal(enginePackage.version, '0.1.0');

/** The extension, generated with its documents under `baseIri`. */
function generate(baseIri) {
  const project = studio.core.emptyProject();
  Object.assign(project.meta, {
    name: 'ServiceOperations',
    title: 'Service operations',
    slug: 'service-operations',
    prefix: 'ops',
    baseIri,
    version: '1.0.0',
    created: '2026-11-26',
    modified: '2026-11-26',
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
  project.elements.push({
    id: 'SupportedApplication',
    label: 'Supported application',
    labels: { en: 'Supported application', fr: 'Application prise en charge' },
    definition: 'An application with defined service support.',
    parents: ['am4:ApplicationComponent'],
    notation: { shape: 'rounded-rectangle', fill: '#bce0de', stroke: '#367873' },
  });
  project.forms = {
    groups: [{ id: 'ServiceSupport', labels: { en: 'Service support', fr: 'Assistance' }, order: 12.5 }],
    nodes: [{
      id: 'SupportedApplicationForm',
      targetClasses: ['SupportedApplication'],
      fields: [{
        path: 'supportTier',
        names: { en: 'Support tier', fr: 'Niveau de support' },
        group: 'ServiceSupport',
        order: 7.5,
        datatype: 'xsd:string',
        minCount: 1,
        maxCount: 1,
      }],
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
    typeIri: ns.ops + 'SupportedApplication', fieldIri: ns.ops + 'supportTier',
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

await writeFile(join(outputPath, 'studio-qualification.json'), JSON.stringify({
  bundleId, manifestIri: sealed.manifestIri, typeIri: sealed.typeIri, fieldIri: sealed.fieldIri,
  shapesPath: documents.find(document => document.iri === sealed.shapesIri).path,
  publication: {
    ...publication, namespace, model: 'published-shop.trig',
    manifestIri: published.manifestIri, shapesIri: published.shapesIri,
    typeIri: published.typeIri, fieldIri: published.fieldIri,
    documents: published.documents.map(({ iri, name }) => ({ iri, name })),
  },
}, null, 2) + '\n');
