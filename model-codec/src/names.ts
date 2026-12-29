import type { Quad } from '@rdfjs/types';
import { modelNameOf } from '@linked.archi/kernel/model-manager/model-queries.js';
import type { RdfStore } from '@linked.archi/kernel/rdf-engine/interfaces.js';

/** Maximum length of a recorded name, in characters. A longer name is cut. The server accepts no longer one. */
const MAX_NAME_LENGTH = 200;

/**
 * Maximum size of a model's recorded names together, in bytes of JSON. The answer that carries them carries the
 * findings of the validation too, and the server reads an answer of at most 64 KiB.
 */
const MAX_NAMES_BYTES = 8 * 1024;

/** A name of the model, with its language tag when it has one. */
export interface ModelName {
  value: string;
  language?: string;
}

function shortened(name: string): string {
  const characters = [...name];
  return characters.length <= MAX_NAME_LENGTH ? name : characters.slice(0, MAX_NAME_LENGTH - 1).join('') + '…';
}

/**
 * Returns the names of the model [modelIri], at most one for each language, so that a list of models can show them
 * without reading any RDF (PD-27). [modelGraph] holds the model's own statements, and [store] has the model loaded.
 * Returns an empty list when the model has no name.
 *
 * The kernel decides which of the model's texts is its name for a reader of a language. So a list shows the same name
 * as a tool that has the model open.
 */
export function modelNames(store: RdfStore, modelIri: string, modelGraph: readonly Quad[]): ModelName[] {
  const names = new Map<string, ModelName>();
  let bytes = 0;
  for (const { subject, object } of modelGraph) {
    if (subject.value !== modelIri || object.termType !== 'Literal') continue;
    const language = object.language.toLowerCase();
    if (names.has(language) || modelNameOf(store, modelIri, language) !== object.value) continue;
    const name: ModelName = { value: shortened(object.value) };
    if (object.language) name.language = object.language;
    bytes += Buffer.byteLength(JSON.stringify(name), 'utf8') + 1;
    if (bytes > MAX_NAMES_BYTES) break;
    names.set(language, name);
  }
  return [...names.values()];
}
