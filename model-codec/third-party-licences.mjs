// Writes dist/third-party-licences.txt, which lists the npm packages that the model codec runs with and their licences.
// Most of the licences ask that their text goes with every copy. dist/model-codec.cjs bundles some of the packages, so
// the list belongs beside it. The build of the hosted service's image runs this script.
import { readdirSync, readFileSync, writeFileSync } from 'node:fs';

// Texts for packages that ship none, as files of third-party/. A package under the Apache License needs no entry,
// because the platform's own LICENSE is that text.
const textsByPackage = {
  '@vocabulary/sh': 'rdf-vocabularies-LICENSE.txt',
  '@zazuko/prefixes': 'rdf-vocabularies-LICENSE.txt',
  // The source repositories of these two have no licence text either. Their package.json names the MIT licence, so the
  // list gives the standard text of that licence.
  '@tpluscode/rdf-ns-builders': 'MIT.txt',
  clownface: 'MIT.txt',
};

const codec = new URL('./', import.meta.url);
const read = (file, folder = codec) =>
  readFileSync(new URL(file, folder), 'utf8').replace(/\r\n/g, '\n').replace(/^\n+|\s+$/g, '');

// Returns the lines that describe the package in the folder, then its licence and notice texts.
function describe(folder) {
  const { name, version, license, author } = JSON.parse(read('package.json', folder));
  const lines = [`${name} ${version}`, `Licence: ${license}`];
  const person = typeof author === 'string' ? author.replace(/\s*[<(].*$/, '') : author?.name;
  if (person) lines.push(`Author:  ${person}`);
  lines.push(`Source:  https://www.npmjs.com/package/${name}/v/${version}`);

  const files = readdirSync(folder).filter((file) => /^(licen[cs]e|notice|copying)([-._]|$)/i.test(file)).sort();
  if (files.length > 0) return { lines, texts: files.map((file) => read(file, folder)) };

  const kept = textsByPackage[name];
  if (!kept && !/Apache-2\.0/.test(license)) {
    throw new Error(`${name} ${version} ships no licence text and declares ${license ?? 'no licence'}. Put the text `
      + 'from its source repository into third-party/, and name the file in model-codec/third-party-licences.mjs.');
  }
  lines.push('The package ships no licence text. This one is from its source repository, or the standard text of its '
    + 'licence.');
  return { lines, texts: [read(kept ? `../third-party/${kept}` : '../LICENSE')] };
}

const { packages } = JSON.parse(read('package-lock.json'));
const folders = Object.keys(packages).filter((path) => path !== '' && !packages[path].dev);
const rule = '='.repeat(80);
const list = folders.map((path) => describe(new URL(`${path}/`, codec)))
  .map(({ lines, texts }) => [rule, ...lines, rule, '', texts.join('\n\n')].join('\n'));
const introduction = `The model codec runs with ${folders.length} npm packages. Each is listed with the licence that `
  + 'it declares and with\nits licence and notice texts.';
writeFileSync(new URL('dist/third-party-licences.txt', codec), `${[introduction, ...list].join('\n\n')}\n`);
