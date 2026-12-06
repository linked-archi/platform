import { array, record, string, unique } from './validate';

export interface ImportFormat { id: string; label: string; mediaType: string; extensions: string[] }
export interface ImportCatalog { maxBytes: number; formats: ImportFormat[] }
export interface ImportJob {
  id: string; filename: string; inputFormat: string; status: string; message: string;
  counts: Record<string, number>; validation: { status: string; message: string };
  conversion: { warnings: number; coverage: string };
  links: Partial<Record<'source' | 'rdf' | 'report', string>>;
}
export const importFinished = (job: ImportJob) => job.status === 'ready' || job.status === 'failed';
const safeId = (id: string) => /^[a-zA-Z0-9_-]{1,128}$/.test(id);

export function parseImportJob(value: unknown): ImportJob {
  const job = record(value, 'import'), id = string(job.id, 'import ID');
  if (!safeId(id)) throw new Error('Invalid import identifier.');
  const status = string(job.status, 'import status');
  if (!['queued', 'converting', 'validating', 'loading', 'ready', 'failed'].includes(status)) throw new Error('Unknown import status.');
  const validation = record(job.validation, 'validation'), links = record(job.links, 'artifact links');
  const conversion = record(job.conversion ?? { warnings: 0, coverage: 'unknown' }, 'conversion');
  const warnings = conversion.warnings;
  if (typeof warnings !== 'number' || !Number.isSafeInteger(warnings) || warnings < 0) throw new Error('Invalid converter warning count.');
  const safeLinks: ImportJob['links'] = {}, counts: Record<string, number> = {};
  for (const kind of ['source', 'rdf', 'report'] as const) {
    if (links[kind] === undefined) continue;
    const expected = `/api/imports/${id}/${kind}`;
    if (links[kind] !== expected) throw new Error('An artifact link is outside this import.');
    safeLinks[kind] = expected;
  }
  for (const [key, count] of Object.entries(record(job.counts, 'counts'))) {
    if (typeof count === 'number' && Number.isSafeInteger(count) && count >= 0) counts[key] = count;
  }
  return { id, filename: string(job.filename, 'filename'), status, message: string(job.message, 'import message', true),
    inputFormat: string(job.inputFormat, 'input format', true) || 'archimate-exchange', counts,
    validation: { status: string(validation.status, 'validation status'), message: string(validation.message, 'validation message', true) },
    conversion: { warnings, coverage: string(conversion.coverage, 'conversion coverage') }, links: safeLinks };
}

export function validateImportFile(file: File, format: ImportFormat, maxBytes: number) {
  if (file.name.toLowerCase().endsWith('.archimate')) throw new Error('Export the native Archi file as ArchiMate Model Exchange XML, then upload the XML.');
  if (!file.size) throw new Error('The selected file is empty.');
  if (file.size > maxBytes) throw new Error(`The file exceeds the ${Math.floor(maxBytes / 1024 / 1024)} MiB upload limit.`);
  if (!format.extensions.some(ext => file.name.toLowerCase().endsWith(ext))) throw new Error(`Choose a ${format.label} file (${format.extensions.join(', ')}), or change the input format.`);
}

/** The application owns ingestion; reusable visualization modules only receive projections. */
export class PrototypeImports {
  constructor(private readonly fetcher: typeof fetch = globalThis.fetch.bind(globalThis)) {}
  private async request(path: string, init: RequestInit = {}, signal?: AbortSignal): Promise<unknown> {
    const timeout = AbortSignal.timeout(init.method === 'POST' ? 90000 : 15000);
    let response: Response;
    try {
      response = await this.fetcher(path, { ...init, credentials: 'same-origin', redirect: 'error',
        headers: { Accept: 'application/json', ...init.headers }, signal: signal ? AbortSignal.any([signal, timeout]) : timeout });
    } catch (reason) {
      if (signal?.aborted) throw reason;
      throw new Error(init.method === 'POST'
        ? 'The upload was not confirmed. Refresh imports before retrying; the server may have accepted it.'
        : 'The local import service is unavailable. Start the backend and retry.');
    }
    if (!response.headers.get('content-type')?.includes('application/json') || !response.body) {
      await response.body?.cancel();
      throw new Error('The import API is unavailable or outdated. Run make up in the platform directory, then retry.');
    }
    const reader = response.body.getReader(), decoder = new TextDecoder();
    let size = 0, text = '';
    try {
      for (;;) {
        const { value, done } = await reader.read(); if (done) break;
        size += value.byteLength;
        if (size > 8 * 1024 * 1024) throw new Error('Import metadata exceeds the 8 MiB response limit.');
        text += decoder.decode(value, { stream: true });
      }
      const payload: unknown = JSON.parse(text + decoder.decode());
      if (!response.ok) {
        const error = record(payload, 'API error');
        throw new Error(string(error.error, 'API error', true) || `The import service returned HTTP ${response.status}.`);
      }
      if (init.method === 'POST' && response.status !== 202) throw new Error('The server did not confirm a queued import. Refresh imports before retrying.');
      return payload;
    } finally { await reader.cancel(); reader.releaseLock(); }
  }
  async formats(signal?: AbortSignal): Promise<ImportCatalog> {
    const payload = record(await this.request('/api/import-formats', {}, signal), 'import formats');
    const maxBytes = payload.maxBytes;
    if (typeof maxBytes !== 'number' || !Number.isSafeInteger(maxBytes) || maxBytes < 1 || maxBytes > 100 * 1024 * 1024) throw new Error('Invalid upload limit.');
    const formats = array(payload.formats, 'formats', 50).map(value => {
      const f = record(value, 'format'), id = string(f.id, 'format ID'), mediaType = string(f.mediaType, 'media type');
      const extensions = array(f.extensions, 'extensions', 20).map(e => string(e, 'extension'));
      if (!safeId(id) || !/^[\w.+-]+\/[\w.+-]+$/.test(mediaType) || !extensions.length || !extensions.every(e => /^\.[a-z0-9]+$/.test(e))) throw new Error('Invalid format definition.');
      return { id, label: string(f.label, 'format label'), mediaType, extensions };
    });
    unique(formats.map(f => f.id), 'format');
    return { formats, maxBytes };
  }
  async list(signal?: AbortSignal): Promise<ImportJob[]> {
    const response = record(await this.request('/api/imports', {}, signal), 'import list');
    const jobs = array(response.imports, 'imports').map(parseImportJob);
    unique(jobs.map(j => j.id), 'import'); return jobs;
  }
  async upload(file: File, format: ImportFormat, maxBytes: number, signal?: AbortSignal): Promise<ImportJob> {
    validateImportFile(file, format, maxBytes);
    return parseImportJob(await this.request('/api/imports', { method: 'POST', body: file,
      headers: { 'Content-Type': format.mediaType, 'X-Input-Format': format.id, 'X-Filename': encodeURIComponent(file.name) } }, signal));
  }
}
