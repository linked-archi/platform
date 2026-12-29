import { createHash } from 'node:crypto';
import { constants, lstatSync, readFileSync, readdirSync, realpathSync } from 'node:fs';
import { dirname, isAbsolute, join } from 'node:path';
import {
  dereferenceUrl, detectFormat, type AssetDocument, type AssetSource,
} from '@linked.archi/kernel/metamodel-manager/asset-sources.js';
import {
  BUNDLED_ASSETS, BUNDLED_CATALOGUE_PATH, CATALOGUE_IRI, getAssetByIri,
} from '@linked.archi/kernel/metamodel-manager/bundled-assets.js';

export const DEFAULT_BUNDLE = 'la-gram-bundled';
/**
 * The bundled sets of the kernel releases, oldest first, each by the SHA-256 of the list of its files. The
 * installed kernel has one of them. A version pinned to one before it is read with the installed set: the pin
 * of a bundled set records what validated the version when it was made. A pin to one after it is refused,
 * since this installation is then older than the one that wrote the version.
 */
const BUNDLED_SETS = [
  '5bfcc619375bf871a1c9c29c2a6e0181b34d359b76dc91cc669af3bc1d4a2062', // kernel 0.1.8
  '2f9f86bb218dcc6dfae12d19df20c072c76e00c6a6baa36ce5e46250fa4abfb2', // kernel 0.1.9 and 0.1.10
  '19054dda64d2e8853209eed7e36d7727b9464d8e326026086a5ee3161c1f6e6c', // kernel 0.1.11
  'e112ce5c172e45cc4e89c7a41ad8f7c5336efbd2343510e7e79c8d23db41199a', // kernel 0.1.12
  '3bbaf7f128410dea70dc7b4dfd7bb48991185715646be86b955957af6ead4cf5', // kernel 0.1.13
  'eb8d85ccee40e5f13ecad6a095437dcfd17cdb6d8a1439db7db17c8acd918366', // kernel 0.1.14 and 0.1.15
  'a8e6be7c7c2d7fafeddf7fb8497293a8bf0b7cd391824594256bc563805e41b3', // kernel 0.1.16 and 0.1.17
];
export const SHA256 = /^[a-f0-9]{64}$/;
export const BUNDLE_ID = /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/;
const safeSegment = /^[A-Za-z0-9._-]+$/;
const ASSET_BYTES = 16 * 1024 * 1024;

export class InputError extends Error {}

/** The documents of a sealed bundle, by the address each is read from. */
export type SealedDocuments = ReadonlyMap<string, AssetDocument>;

export function requireInput(condition: unknown, message: string): asserts condition {
  if (!condition) throw new InputError(message);
}

export function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

const sha256 = (bytes: string | Buffer) => createHash('sha256').update(bytes).digest('hex');

export function decodeUtf8(bytes: Buffer, description: string): string {
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
  } catch {
    throw new InputError(`${description} must be UTF-8.`);
  }
}

function readBundledFiles(root: string) {
  const files = new Map<string, Buffer>();
  function walk(directory: string, prefix: string) {
    for (const entry of readdirSync(directory, { withFileTypes: true })) {
      const path = join(directory, entry.name);
      const relative = prefix + entry.name;
      if (entry.isDirectory()) walk(path, relative + '/');
      else if (entry.isFile() && lstatSync(path).size <= ASSET_BYTES) files.set(relative, readFileSync(path));
      else throw new Error('The installed kernel asset bundle has an unsupported entry.');
    }
  }
  if (!lstatSync(root).isDirectory()) throw new Error('The installed kernel assets directory is unavailable.');
  walk(root, '');
  const index = [...files.keys()].sort().map(path => `${path}\t${sha256(files.get(path)!)}\n`).join('');
  const digest = sha256(index);
  const position = BUNDLED_SETS.indexOf(digest);
  if (position < 0) throw new Error('The installed kernel assets do not match a released bundle.');
  return { files, digest, earlier: BUNDLED_SETS.slice(0, position) };
}

function installedAssets() {
  return readBundledFiles(join(dirname(require.resolve('@linked.archi/kernel/package.json')), 'assets'));
}

/** The bundled set of the installed kernel, and the earlier ones a version may be pinned to. */
export function bundledSets() {
  const { digest, earlier } = installedAssets();
  return { bundledAssetsSha256: digest, earlierBundledAssetsSha256: earlier };
}

function readSealedFile(root: string, relative: string, limit: number): Buffer {
  const segments = relative.split('/');
  requireInput(segments.every(part => safeSegment.test(part) && part !== '.' && part !== '..'),
    'The metamodel bundle contains an unsafe file path.');
  let path = root;
  try {
    for (const segment of segments.slice(0, -1)) {
      path = join(path, segment);
      requireInput(lstatSync(path).isDirectory(), 'Metamodel assets must be inside the sealed bundle directory.');
    }
    path = join(path, segments.at(-1)!);
    const info = lstatSync(path);
    requireInput(info.isFile() && info.size <= limit, 'A metamodel asset is not a regular file or is too large.');
    const bytes = readFileSync(path, { flag: constants.O_RDONLY | constants.O_NOFOLLOW });
    requireInput(bytes.length <= limit, 'A metamodel asset is too large.');
    return bytes;
  } catch (error) {
    if (error instanceof InputError) throw error;
    throw new InputError(`The sealed metamodel bundle is missing ${relative}.`);
  }
}

function readExtension(bundleId: string, directory: string) {
  requireInput(isAbsolute(directory), 'The sealed metamodel bundle directory must be absolute.');
  let root: string;
  try {
    requireInput(lstatSync(directory).isDirectory(), 'The metamodel bundle directory must be a regular directory.');
    root = realpathSync(directory);
  } catch (error) {
    if (error instanceof InputError) throw error;
    throw new InputError('The sealed metamodel bundle directory is unavailable.');
  }

  const index = readSealedFile(root, `${bundleId}.json`, 1024 * 1024);
  let manifest: unknown;
  try {
    manifest = JSON.parse(decodeUtf8(index, 'The metamodel bundle index'));
  } catch {
    throw new InputError('The sealed metamodel bundle index is not valid UTF-8 JSON.');
  }
  requireInput(isRecord(manifest) && Array.isArray(manifest.documents) && manifest.documents.length > 0 &&
    manifest.documents.length <= 256, 'The sealed metamodel bundle must list its documents.');
  const builtIn = new Set([
    dereferenceUrl(CATALOGUE_IRI),
    ...BUNDLED_ASSETS.flatMap(asset => [asset.ontologyIri, asset.versionIri].filter(Boolean).map(iri => dereferenceUrl(iri!))),
  ]);
  const documents = new Map<string, AssetDocument>();
  const hashes: string[] = [];
  let totalBytes = 0;
  for (const entry of manifest.documents) {
    requireInput(isRecord(entry) && typeof entry.iri === 'string' && /^https?:\/\/[^\s]+$/u.test(entry.iri) &&
      typeof entry.path === 'string' && /\.(?:ttl|trig|nt|nq)$/i.test(entry.path) &&
      typeof entry.sha256 === 'string' && SHA256.test(entry.sha256), 'A sealed metamodel document entry is invalid.');
    const key = dereferenceUrl(entry.iri);
    requireInput(!builtIn.has(key) && !documents.has(key), 'A metamodel document is duplicated or shadows a bundled asset.');
    const bytes = readSealedFile(root, entry.path, ASSET_BYTES);
    totalBytes += bytes.length;
    requireInput(totalBytes <= 64 * 1024 * 1024 && sha256(bytes) === entry.sha256,
      'A sealed metamodel document failed its SHA-256 or size check.');
    documents.set(key, {
      documentIri: entry.iri, text: decodeUtf8(bytes, 'A sealed metamodel document'),
      format: detectFormat(null, entry.path), origin: 'uploaded', location: entry.path,
    });
    hashes.push(`${entry.iri}\t${entry.path}\t${entry.sha256}\n`);
  }
  // A set is identified by what it holds. The bundled set it is loaded beside is recorded with each version
  // on it, and is no part of this digest: a kernel release leaves a published set its identifier.
  const digest = sha256(['linked-archi.model-assets/v2', bundleId, sha256(index), hashes.sort().join('')].join('\n'));
  return { documents, digest };
}

/**
 * Opens the assets of a run: the installed bundled set and, for a set of its own, its sealed documents.
 * [expected] is the pin a stored version names. The answer's pin is the one the run was made with: for the
 * bundled set the installed one, also where [expected] is an earlier one.
 */
export function openAssetBundle(bundleId: string, directory?: string, expected?: string) {
  const { files: base, digest: bundled, earlier } = installedAssets();
  requireInput(bundleId === DEFAULT_BUNDLE || directory, 'A sealed metamodel bundle directory is required.');
  const extension = bundleId === DEFAULT_BUNDLE ? undefined : readExtension(bundleId, directory!);
  const digest = extension?.digest ?? bundled;
  if (expected && expected !== digest) {
    requireInput(extension || !BUNDLED_SETS.includes(expected) || earlier.includes(expected),
      'The version is pinned to a later bundled metamodel set than the installed one.');
    requireInput(!extension && earlier.includes(expected), 'The metamodel bundle differs from its stored SHA-256 pin.');
  }
  const source: AssetSource = {
    kind: 'chain',
    async fetch(documentIri) {
      const doc = extension?.documents.get(dereferenceUrl(documentIri));
      if (doc) return { ...doc, documentIri };
      const asset = getAssetByIri(documentIri);
      const path = documentIri === CATALOGUE_IRI ? BUNDLED_CATALOGUE_PATH : asset?.path;
      if (!path) return null;
      const bytes = base.get(path);
      if (!bytes) throw new Error('The installed kernel is missing a bundled asset.');
      return { documentIri, text: decodeUtf8(bytes, 'A bundled asset'), format: 'text/turtle',
        origin: 'bundled', location: path, role: asset?.role };
    },
  };
  return { source, pin: { id: bundleId, sha256: digest }, bundled, documents: extension?.documents };
}
