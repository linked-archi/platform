import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { dirname, join, resolve } from 'node:path';

const [enginePath, outputPath] = process.argv.slice(2).map(path => resolve(path));
assert.ok(enginePath && outputPath, 'Pass the published Studio engine entry point and the fixture directory');
const require = createRequire(import.meta.url);
const studio = require(enginePath);
const enginePackage = JSON.parse(await readFile(join(dirname(enginePath), 'package.json'), 'utf8'));
assert.equal(enginePackage.name, '@linked.archi/metamodel-engine');
assert.equal(enginePackage.version, '0.1.0');

const project = studio.core.emptyProject();
Object.assign(project.meta, {
  name: 'ServiceOperations',
  title: 'Service operations',
  slug: 'service-operations',
  prefix: 'ops',
  baseIri: 'https://qualification.example.org/studio/operations/1.0.0/',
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
const bundleId = 'studio-operations-v1';
const bundles = join(outputPath, 'bundles');
await mkdir(bundles, { recursive: true });
assert.deepEqual(generated.map(document => document.kind).sort(), Object.keys(identifiers).sort());
const documents = [];
for (const { kind, name, content } of generated) {
  const uri = identifiers[kind];
  assert.ok(uri, kind);
  const sha256 = createHash('sha256').update(content).digest('hex');
  await writeFile(join(bundles, name), content);
  documents.push({ iri: uri, path: name, sha256 });
}
await writeFile(join(bundles, bundleId + '.json'), JSON.stringify({ documents }, null, 2) + '\n');

// Keep the canonical Shop rendering/provenance and use the extension in its own semantic statement.
const shop = await readFile(new URL('../contracts/qualification/branch-interop/shop.trig', import.meta.url), 'utf8');
const typeIri = ns.ops + 'SupportedApplication';
const fieldIri = ns.ops + 'supportTier';
const declared = 'arch:modelConformsToMetamodel am4mm:ArchiMate4';
const payment = 'm:payments a am4:ApplicationComponent;';
assert.equal(shop.split(declared).length, 2);
assert.equal(shop.split(payment).length, 2);
const model = shop
  .replace(declared, `${declared}, <${edition.metamodelIri}>`)
  .replace(payment, `${payment}\n    a <${typeIri}>;\n    <${fieldIri}> "Standard";`);
await writeFile(join(outputPath, 'studio-shop.trig'), model);
await writeFile(join(outputPath, 'studio-qualification.json'), JSON.stringify({
  bundleId, manifestIri: edition.metamodelIri, typeIri, fieldIri,
  shapesPath: documents.find(document => document.iri === ns.opssh).path,
}, null, 2) + '\n');
