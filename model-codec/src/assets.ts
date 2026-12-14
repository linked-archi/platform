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
const DEFAULT_BUNDLE_SHA = '5bfcc619375bf871a1c9c29c2a6e0181b34d359b76dc91cc669af3bc1d4a2062';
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
  if (sha256(index) !== DEFAULT_BUNDLE_SHA) throw new Error('The installed kernel assets do not match the released bundle.');
  return files;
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
  const digest = sha256(['linked-archi.model-assets/v1', bundleId, DEFAULT_BUNDLE_SHA, sha256(index),
    hashes.sort().join('')].join('\n'));
  return { documents, digest };
}

export function openAssetBundle(bundleId: string, directory?: string, expected?: string) {
  const base = readBundledFiles(join(dirname(require.resolve('@linked.archi/kernel/package.json')), 'assets'));
  requireInput(bundleId === DEFAULT_BUNDLE || directory, 'A sealed metamodel bundle directory is required.');
  const extension = bundleId === DEFAULT_BUNDLE ? undefined : readExtension(bundleId, directory!);
  const digest = extension?.digest ?? DEFAULT_BUNDLE_SHA;
  requireInput(!expected || digest === expected, 'The metamodel bundle differs from its stored SHA-256 pin.');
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
  return { source, pin: { id: bundleId, sha256: digest }, documents: extension?.documents };
}
