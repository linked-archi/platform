import { parseMapDefinition, type MapDefinition } from '@linked.archi/view-contracts';
export interface SavedView { id: string; definition: MapDefinition }
export const catalogKey = 'linked-archi.view-definitions.v1';
export function parseSavedViews(raw: string | null): SavedView[] {
  if (!raw) return [];
  if (raw.length > 150000) throw new Error('The local view catalog is too large.');
  const value: unknown = JSON.parse(raw);
  if (!Array.isArray(value) || value.length > 100) throw new Error('Invalid local view catalog.');
  const result = value.map(entry => {
    if (!entry || typeof entry !== 'object' || typeof entry.id !== 'string' || entry.id.length > 100) throw new Error('Invalid saved view.');
    return { id: entry.id, definition: parseMapDefinition(entry.definition) };
  });
  if (new Set(result.map(v => v.id)).size !== result.length) throw new Error('Duplicate saved view identifiers.');
  return result;
}
