export function record(value: unknown, name: string): Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error(`Invalid ${name}: expected an object.`);
  return value as Record<string, unknown>;
}
export function array(value: unknown, name: string, limit = 10000): unknown[] {
  if (!Array.isArray(value) || value.length > limit) throw new Error(`Invalid ${name}: expected at most ${limit} entries.`);
  return value;
}
export function string(value: unknown, name: string, optional = false): string {
  if (optional && (value === undefined || value === null)) return '';
  if (typeof value !== 'string' || value.length > 20000 || (!optional && !value)) throw new Error(`Invalid ${name}: expected text.`);
  return value;
}
export function unique(ids: string[], name: string) { if (new Set(ids).size !== ids.length) throw new Error(`Duplicate ${name} identifiers.`); }
export function boolean(value: unknown, name: string): boolean { if (typeof value !== 'boolean') throw new Error(`Invalid ${name}: expected boolean.`); return value; }
export function scalar(value: unknown, name: string): string | number {
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  return string(value, name, true);
}
