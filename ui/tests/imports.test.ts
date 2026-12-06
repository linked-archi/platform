import { expect, it, vi } from 'vitest';
import { PrototypeImports, parseImportJob, validateImportFile } from '@linked.archi/view-adapters';
const format = { id: 'bpmn', label: 'BPMN 2.0 XML', mediaType: 'application/xml', extensions: ['.bpmn', '.xml'] };
const job = { id: 'example', filename: 'example.bpmn', inputFormat: 'bpmn', status: 'queued', message: 'Queued', counts: {},
  validation: { status: 'pending', message: '' }, links: { source: '/api/imports/example/source' }, conversion: { warnings: 0, coverage: 'converter-subset' } };
it('sends original bytes, an explicit format and an encoded filename as a single upload', async () => {
  const file = new File(['<definitions/>'], 'model é.bpmn');
  const fetcher = vi.fn(async () => Response.json(job, { status: 202 }));
  const result = await new PrototypeImports(fetcher).upload(file, format, 1000);
  expect(result.status).toBe('queued'); expect(fetcher).toHaveBeenCalledOnce();
  const [url, init] = vi.mocked(fetcher).mock.calls[0] as unknown as [string, RequestInit];
  expect(url).toBe('/api/imports'); expect(init.body).toBe(file);
  expect(init.headers).toMatchObject({ 'Content-Type': 'application/xml', 'X-Input-Format': 'bpmn', 'X-Filename': 'model%20%C3%A9.bpmn' });
  expect(init.redirect).toBe('error');
});
it('rejects empty, oversized, wrong-format and native Archi files before sending', async () => {
  const fetcher = vi.fn(), api = new PrototypeImports(fetcher);
  for (const file of [new File([], 'empty.bpmn'), new File(['abcdef'], 'large.bpmn'), new File(['x'], 'native.archimate'), new File(['x'], 'wrong.json')]) {
    await expect(api.upload(file, format, 5)).rejects.toThrow();
  }
  expect(fetcher).not.toHaveBeenCalled();
  expect(() => validateImportFile(new File(['x'], 'native.archimate'), format, 50)).toThrow('Exchange XML');
});
it('surfaces server validation failures and never automatically retries uncertain uploads', async () => {
  const file = new File(['<invalid/>'], 'bad.bpmn');
  await expect(new PrototypeImports(async () => Response.json({ error: 'Wrong BPMN namespace.' }, { status: 400 })).upload(file, format, 1000)).rejects.toThrow('Wrong BPMN namespace');
  const fetcher = vi.fn(async () => { throw new TypeError('Network failed'); });
  await expect(new PrototypeImports(fetcher).upload(file, format, 1000)).rejects.toThrow('Refresh imports before retrying');
  expect(fetcher).toHaveBeenCalledOnce();
});
it('rejects artifact links outside the import and preserves failed-job validation evidence', () => {
  expect(() => parseImportJob({ ...job, links: { source: 'https://example.org/private' } })).toThrow('outside');
  expect(() => parseImportJob({ ...job, links: { rdf: '/api/imports/other/rdf' } })).toThrow('outside');
  expect(parseImportJob({ ...job, status: 'failed', message: 'Conversion failed.' })).toMatchObject({ status: 'failed', validation: { status: 'pending' } });
});
it('discovers only advertised formats and refuses malformed catalogs', async () => {
  const catalog = await new PrototypeImports(async () => Response.json({ maxBytes: 200, formats: [format] })).formats();
  expect(catalog.formats.map(f => f.id)).toEqual(['bpmn']);
  await expect(new PrototypeImports(async () => Response.json({ maxBytes: -1, formats: [format] })).formats()).rejects.toThrow('limit');
  await expect(new PrototypeImports(async () => Response.json({ maxBytes: 200, formats: [format, format] })).formats()).rejects.toThrow('Duplicate');
});
