<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import { PrototypeImports, importFinished, validateImportFile, type ImportCatalog, type ImportJob } from '@linked.archi/view-adapters';
const emit = defineEmits<{ changed: []; open: [id: string] }>();
const client = new PrototypeImports(), lifetime = new AbortController();
const catalog = ref<ImportCatalog>(), formatId = ref('archimate-exchange'), file = ref<File>();
const jobs = ref<ImportJob[]>([]), busy = ref(false), refreshing = ref(false), error = ref(''), message = ref('');
const input = ref<HTMLInputElement>(), focused = ref('');
const format = computed(() => catalog.value?.formats.find(f => f.id === formatId.value));
let timer: ReturnType<typeof setTimeout> | undefined;
let refreshController: AbortController | undefined;
const activeJobs = computed(() => jobs.value.filter(j => !importFinished(j) || j.id === focused.value));
const historyJobs = computed(() => jobs.value.filter(j => importFinished(j) && j.id !== focused.value));

function choose(selected?: File) {
  error.value = ''; message.value = ''; file.value = selected;
  if (!selected || !catalog.value) return;
  // .xml is ambiguous: retain an explicitly selected XML format.
  const matching = catalog.value.formats.filter(f => f.extensions.some(ext => selected.name.toLowerCase().endsWith(ext)));
  if (matching.length === 1) formatId.value = matching[0].id;
  if (format.value) {
    try { validateImportFile(selected, format.value, catalog.value.maxBytes); }
    catch (reason) { error.value = reason instanceof Error ? reason.message : 'Invalid file.'; }
  }
}
function dropped(event: DragEvent) {
  if (busy.value) return;
  if (event.dataTransfer?.files.length !== 1) { error.value = 'Choose one model file per import.'; return; }
  choose(event.dataTransfer.files[0]);
}
async function refresh() {
  clearTimeout(timer); refreshController?.abort();
  const controller = refreshController = new AbortController(); refreshing.value = true;
  const signal = AbortSignal.any([controller.signal, lifetime.signal]);
  try {
    const next = await client.list(signal);
    if (signal.aborted) return;
    const completed = next.some(j => importFinished(j) && jobs.value.some(old => old.id === j.id && !importFinished(old)));
    jobs.value = next;
    if (completed) emit('changed');
    if (next.some(j => !importFinished(j))) timer = setTimeout(() => { void refresh(); }, 2000);
  } catch (reason) {
    if (!signal.aborted) error.value = reason instanceof Error ? reason.message : 'Import status is unavailable.';
  } finally { if (!signal.aborted) refreshing.value = false; }
}
async function connect() {
  error.value = '';
  try {
    catalog.value = await client.formats(lifetime.signal);
    if (!format.value) formatId.value = catalog.value.formats[0]?.id ?? '';
    await refresh();
  } catch (reason) { if (!lifetime.signal.aborted) error.value = reason instanceof Error ? reason.message : 'Import service is unavailable.'; }
}
async function upload() {
  if (!file.value || !format.value || !catalog.value || busy.value) return;
  busy.value = true; error.value = ''; message.value = '';
  clearTimeout(timer); refreshController?.abort();
  try {
    const job = await client.upload(file.value, format.value, catalog.value.maxBytes, lifetime.signal);
    if (lifetime.signal.aborted) return;
    jobs.value = [job, ...jobs.value.filter(j => j.id !== job.id)]; focused.value = job.id;
    message.value = 'Upload accepted. Conversion, validation and storage continue on the server.';
    file.value = undefined; if (input.value) input.value.value = '';
    emit('changed'); await refresh();
  } catch (reason) { if (!lifetime.signal.aborted) error.value = reason instanceof Error ? reason.message : 'The upload could not be confirmed.'; }
  finally { if (!lifetime.signal.aborted) busy.value = false; }
}
onMounted(connect);
onBeforeUnmount(() => { clearTimeout(timer); lifetime.abort(); refreshController?.abort(); });
</script>

<template>
  <section class="import-panel panel" aria-label="Import models">
    <div class="section-heading"><h2>Import a model</h2><button class="text-button" :disabled="busy || refreshing" @click="connect">Refresh imports</button></div>
    <p class="import-description">Upload a source file to convert it, validate it and store its RDF in this local workspace. Each upload creates a separate import.</p>
    <form @submit.prevent="upload">
      <label>Input format<select v-model="formatId" aria-label="Input format" :disabled="busy || !catalog" @change="choose(file)"><option v-for="f in catalog?.formats ?? []" :key="f.id" :value="f.id">{{ f.label }}</option></select></label>
      <div class="file-drop" @dragover.prevent @drop.prevent="dropped">
        <label for="model-upload">{{ file ? file.name : 'Choose a model file or drop it here' }}</label>
        <input id="model-upload" ref="input" type="file" aria-label="Model file" :accept="format?.extensions.join(',')" :disabled="busy || !catalog" @change="choose(($event.target as HTMLInputElement).files?.[0])">
        <small v-if="catalog">{{ format?.extensions.join(', ') }} · up to {{ Math.floor(catalog.maxBytes / 1024 / 1024) }} MiB</small>
      </div>
      <p v-if="formatId === 'archimate-exchange'" class="import-hint">From Archi, export <strong>ArchiMate Model Exchange XML</strong> first. Native .archimate files cannot be uploaded directly.</p>
      <p v-else-if="formatId === 'bpmn'" class="import-hint">BPMN 2.0 XML using the full BPMN mapping. External model imports are not supported.</p>
      <p v-else-if="formatId === 'plantuml'" class="import-hint">One self-contained class, component, sequence or use-case diagram per file. Includes and external themes are not supported.</p>
      <div class="import-actions"><button class="button primary" type="submit" :disabled="busy || !file || !format">{{ busy ? 'Uploading…' : 'Upload and convert' }}</button><span v-if="busy" role="status">Sending the file…</span></div>
    </form>
    <p v-if="error" class="error-banner" role="alert">{{ error }}</p>
    <p v-if="message" class="import-message" role="status">{{ message }}</p>
    <p class="import-hint">Formats are supplied by the running backend. Already-converted RDF and the remaining notation integrations are planned.</p>
    <div v-if="activeJobs.length" class="import-jobs" aria-live="polite">
      <article v-for="job in activeJobs" :key="job.id" class="import-job" :data-import-id="job.id">
        <div class="job-title"><h3>{{ job.filename }}</h3><span class="tag">{{ job.status }}</span></div>
        <p>{{ job.message }}</p>
        <ol class="import-stages" aria-label="Import stages"><li v-for="stage in ['queued', 'converting', 'validating', 'loading', 'ready']" :key="stage" :aria-current="job.status === stage ? 'step' : undefined">{{ stage }}</li></ol>
        <p class="import-hint">Validation: {{ job.validation.status }}. {{ job.validation.message }}</p>
        <p v-if="job.conversion.coverage === 'converter-subset'" class="import-hint">Converter subset · {{ job.conversion.warnings }} warnings recorded. Full source-count equivalence is not verified; the original file is retained.</p>
        <div class="job-links"><button v-if="job.status === 'ready'" class="button" @click="emit('open', job.id)">Open graph</button><a v-for="(href, kind) in job.links" :key="kind" :href="href" download>{{ kind === 'source' ? 'Original file' : kind === 'rdf' ? 'Converted RDF' : 'Validation report' }}</a></div>
      </article>
    </div>
    <details v-if="historyJobs.length" class="import-history"><summary>Import history · {{ historyJobs.length }}</summary><article v-for="job in historyJobs" :key="job.id" class="import-job" :data-import-id="job.id"><div class="job-title"><h3>{{ job.filename }}</h3><span class="tag">{{ job.status }}</span></div><p>{{ job.message }}</p><p class="import-hint">Validation: {{ job.validation.status }} · {{ job.counts.elements ?? 0 }} entities · {{ job.counts.relationships ?? 0 }} relationships</p><div class="job-links"><button v-if="job.status === 'ready'" class="button" @click="emit('open', job.id)">Open graph</button><a v-for="(href, kind) in job.links" :key="kind" :href="href" download>{{ kind === 'source' ? 'Original file' : kind === 'rdf' ? 'Converted RDF' : 'Validation report' }}</a></div></article></details>
  </section>
</template>

<style scoped>
.import-panel{margin-bottom:30px}.import-description,.import-job p{font-size:13px;line-height:1.7;color:var(--la-muted)}form{display:grid;grid-template-columns:minmax(180px,1fr) minmax(220px,2fr);gap:14px;align-items:start}form>label{display:grid;gap:8px;font-size:12px;color:var(--la-muted)}select{width:100%;padding:10px;border:1px solid var(--la-line);border-radius:6px;background:white;color:var(--la-ink)}.file-drop{border:1px dashed #8daab7;border-radius:8px;padding:16px;display:grid;gap:10px;min-width:0;background:var(--la-bg)}.file-drop label{font-size:13px;overflow-wrap:anywhere}.file-drop input{max-width:100%;font-size:12px}.file-drop small{font-size:11px;color:var(--la-muted)}.import-hint{font-size:12px!important;color:var(--la-muted);line-height:1.7;grid-column:1/-1;margin:0}.import-actions{grid-column:1/-1;display:flex;gap:16px;align-items:center;font-size:12px}.import-message{font-size:13px;color:var(--la-link-dark)}.import-panel>.import-hint{margin-top:15px}.import-jobs,.import-history{margin-top:20px}.import-job{padding:16px 0;border-top:1px solid var(--la-line)}.job-title{display:flex;align-items:center;gap:12px;justify-content:space-between}.job-title h3{font-size:14px;margin:0;overflow-wrap:anywhere}.job-links{display:flex;align-items:center;gap:18px;flex-wrap:wrap;margin-top:12px}.job-links a{font-size:12px;color:var(--la-link-dark)}.import-stages{display:flex;list-style:none;padding:0;gap:10px;flex-wrap:wrap;font-size:11px;color:var(--la-muted)}.import-stages li{padding:6px 9px;border-radius:5px;background:var(--la-soft)}.import-stages li[aria-current]{background:var(--la-teal-soft);color:var(--la-link-dark);outline:1px solid var(--la-teal)}.import-history summary{font-size:13px;cursor:pointer;padding:12px 0;color:var(--la-link-dark)}@media(max-width:760px){form{grid-template-columns:1fr}.import-panel{padding:16px}.job-links{gap:12px}}
</style>
