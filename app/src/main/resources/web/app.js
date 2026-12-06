"use strict";

const elements = {
  input: document.querySelector("#file-input"),
  choose: document.querySelector("#choose-file"),
  zone: document.querySelector("#drop-zone"),
  title: document.querySelector("#drop-title"),
  hint: document.querySelector("#drop-hint"),
  transfer: document.querySelector("#transfer-progress"),
  message: document.querySelector("#upload-message"),
  uploadError: document.querySelector("#upload-error"),
  collectionError: document.querySelector("#collection-error"),
  list: document.querySelector("#imports-list"),
  listStatus: document.querySelector("#list-status"),
  empty: document.querySelector("#empty-state"),
  count: document.querySelector("#import-count"),
  refresh: document.querySelector("#refresh-imports"),
  announcements: document.querySelector("#job-announcements"),
};

const jobs = new Map();
const cards = new Map();
const pendingStatuses = new Set(["queued", "converting", "validating", "loading"]);
const statusLabels = {
  queued: "Queued",
  converting: "Converting",
  validating: "Validating",
  loading: "Saving model",
  ready: "Ready",
  failed: "Import failed",
};
const validationLabels = {
  pending: "Validation pending",
  conforms: "Validation passed",
  nonconforming: "Validation has findings",
  error: "Validation could not complete",
};
const stages = ["queued", "converting", "validating", "loading"];
const dateFormat = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" });
const numberFormat = new Intl.NumberFormat();
let uploading = false;
let loadedList = false;
let refreshing = false;
let pollTimer;
let polling = false;
let dragDepth = 0;

function node(tag, className, text) {
  const result = document.createElement(tag);
  if (className) result.className = className;
  if (text !== undefined) result.textContent = text;
  return result;
}

function showError(target, message) {
  target.textContent = message || "";
  target.hidden = !message;
}

async function request(url, options = {}) {
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), 60000);
  try {
    const response = await fetch(url, { ...options, signal: controller.signal });
    const body = await response.json().catch(() => null);
    if (!response.ok) {
      throw new Error(body?.error || `The server returned an error (${response.status}).`);
    }
    if (!body || typeof body !== "object") throw new Error("The server returned an unreadable response.");
    return body;
  } catch (error) {
    if (error.name === "AbortError") throw new Error("The request took too long. Check your connection and refresh the import list before trying again.");
    if (error instanceof TypeError) throw new Error("Cannot reach the local workspace. Check that the application is running, then try again.");
    throw error;
  } finally {
    window.clearTimeout(timeout);
  }
}

function validJob(job) {
  return job && typeof job.id === "string" && typeof job.status === "string";
}

function saveJob(job, announce = false) {
  if (!validJob(job)) throw new Error("The server returned an incomplete import status.");
  const previous = jobs.get(job.id);
  // A slower list or poll response must not undo a newer state already received.
  const previousTime = Date.parse(previous?.updatedAt);
  const incomingTime = Date.parse(job.updatedAt);
  if (Number.isFinite(previousTime) && Number.isFinite(incomingTime) && incomingTime < previousTime) return;
  jobs.set(job.id, job);
  if (announce && previous?.status !== job.status) {
    elements.announcements.textContent = `${job.filename || "Model"}: ${statusLabels[job.status] || job.status}.`;
  }
}

function safeLink(value) {
  if (typeof value !== "string") return null;
  try {
    const url = new URL(value, window.location.href);
    return url.origin === window.location.origin && /^https?:$/.test(url.protocol) ? url.href : null;
  } catch {
    return null;
  }
}

function createCard(job) {
  const card = node("article", "import-card");
  card.dataset.status = job.status;
  const filename = typeof job.filename === "string" ? job.filename : "Untitled model";
  const heading = node("div", "card-heading");
  const fileSymbol = node("span", "file-symbol", "XML");
  fileSymbol.setAttribute("aria-hidden", "true");
  heading.append(fileSymbol);
  const titleBlock = node("div", "card-title-block");
  const title = node("h3", "card-title", filename);
  title.id = `import-${job.id}`;
  card.setAttribute("aria-labelledby", title.id);
  titleBlock.append(title);
  const timestamp = Date.parse(job.createdAt);
  if (Number.isFinite(timestamp)) {
    const date = node("time", "card-date", dateFormat.format(timestamp));
    date.dateTime = new Date(timestamp).toISOString();
    titleBlock.append(date);
  }
  heading.append(titleBlock);
  const hasFindings = job.status === "ready" && job.validation?.status === "nonconforming";
  const badge = node("span", `status-badge ${pendingStatuses.has(job.status) ? "is-processing" : `is-${job.status}`}${hasFindings ? " has-findings" : ""}`,
    hasFindings ? "Ready · findings" : statusLabels[job.status] || "Processing");
  heading.append(badge);
  card.append(heading);

  if (job.message) card.append(node("p", "card-message", job.message));
  if (pendingStatuses.has(job.status)) {
    const processing = node("div", "processing");
    const track = node("div", "progress-track");
    track.setAttribute("role", "progressbar");
    track.setAttribute("aria-label", `${filename}: import stage`);
    track.setAttribute("aria-valuemin", "0");
    track.setAttribute("aria-valuemax", "4");
    track.setAttribute("aria-valuenow", String(stages.indexOf(job.status)));
    track.setAttribute("aria-valuetext", statusLabels[job.status]);
    const fill = node("div", "progress-fill");
    fill.style.width = `${[7, 30, 58, 83][stages.indexOf(job.status)]}%`;
    track.append(fill);
    const labels = node("div", "stage-labels");
    labels.setAttribute("aria-hidden", "true");
    for (const stage of stages) labels.append(node("span", stage === job.status ? "current-stage" : "", statusLabels[stage]));
    processing.append(track, labels);
    card.append(processing);
  }

  if (job.counts && (job.status === "ready" || job.status === "failed")) {
    const counts = node("dl", "counts");
    for (const [key, label] of [["elements", "Elements"], ["relationships", "Relationships"], ["capabilities", "Capabilities"], ["views", "Views"]]) {
      const value = job.counts[key];
      if (typeof value !== "number" || !Number.isFinite(value)) continue;
      const item = node("div", "count-item");
      item.append(node("dt", "", label), node("dd", "", numberFormat.format(value)));
      counts.append(item);
    }
    if (counts.childElementCount) card.append(counts);
    const details = [];
    if (typeof job.counts.statements === "number") details.push(`${numberFormat.format(job.counts.statements)} RDF statements`);
    if (typeof job.counts.graphs === "number") details.push(`${numberFormat.format(job.counts.graphs)} named graphs`);
    if (details.length) card.append(node("p", "dataset-count", details.join(" · ")));
  }

  if (job.status === "ready") {
    const actions = node("div", "explore-actions");
    for (const [view, label, className] of [["graph", "Explore graph →", "button-primary"], ["capabilities", "Capability map", "button-secondary"]]) {
      const button = node("button", `button ${className}`, label);
      button.type = "button";
      button.dataset.explore = view;
      button.dataset.importId = job.id;
      button.addEventListener("click", () => window.LinkedArchiViews.open(job, view));
      actions.append(button);
    }
    card.append(actions);
  }

  const footer = node("div", "card-footer");
  if (job.validation?.status) {
    const validation = node("p", `validation is-${job.validation.status}`, validationLabels[job.validation.status] || "Validation status unavailable");
    if (job.validation.message) validation.append(node("span", "", ` · ${job.validation.message}`));
    footer.append(validation);
  }
  const downloads = node("nav", "download-links");
  downloads.setAttribute("aria-label", `Downloads for ${filename}`);
  for (const [key, label] of [["source", "Source XML"], ["rdf", "Linked data (TriG)"], ["report", "Validation report"]]) {
    const href = safeLink(job.links?.[key]);
    if (!href) continue;
    const link = node("a", "", label);
    link.href = href;
    link.setAttribute("download", "");
    downloads.append(link);
  }
  if (downloads.childElementCount) footer.append(downloads);
  if (footer.childElementCount) card.append(footer);
  return card;
}

function render() {
  const ordered = [...jobs.values()].sort((a, b) => (Date.parse(b.createdAt) || 0) - (Date.parse(a.createdAt) || 0));
  elements.count.textContent = String(ordered.length);
  elements.count.hidden = !ordered.length;
  elements.empty.hidden = !loadedList || ordered.length > 0;
  elements.listStatus.hidden = loadedList || ordered.length > 0;
  // Preserve unchanged cards and focused download links while polling other imports.
  for (const [position, job] of ordered.entries()) {
    const signature = JSON.stringify(job);
    let cached = cards.get(job.id);
    if (!cached || cached.signature !== signature) {
      const replacement = createCard(job);
      if (cached) cached.element.replaceWith(replacement);
      cached = { element: replacement, signature };
      cards.set(job.id, cached);
    }
    if (elements.list.children[position] !== cached.element) elements.list.insertBefore(cached.element, elements.list.children[position] || null);
  }
}

function schedulePoll(delay = 1100) {
  window.clearTimeout(pollTimer);
  if ([...jobs.values()].some(job => pendingStatuses.has(job.status))) pollTimer = window.setTimeout(poll, delay);
}

async function poll() {
  if (polling) return;
  polling = true;
  const pending = [...jobs.values()].filter(job => pendingStatuses.has(job.status));
  const results = await Promise.allSettled(pending.map(async job => {
    const latest = await request(`/api/imports/${encodeURIComponent(job.id)}`);
    saveJob(latest, true);
  }));
  const failure = results.find(result => result.status === "rejected");
  showError(elements.collectionError, failure ? `${failure.reason.message} Status checks will retry automatically.` : "");
  render();
  polling = false;
  schedulePoll(failure ? 4000 : 1100);
}

async function refresh() {
  if (refreshing) return;
  refreshing = true;
  elements.refresh.disabled = true;
  try {
    const response = await request("/api/imports");
    if (!Array.isArray(response.imports)) throw new Error("The server returned an unreadable import list.");
    for (const job of response.imports) saveJob(job);
    loadedList = true;
    showError(elements.collectionError, "");
    render();
    schedulePoll();
  } catch (error) {
    showError(elements.collectionError, `${error.message} Use Refresh to try again.`);
    elements.listStatus.hidden = true;
  } finally {
    refreshing = false;
    elements.refresh.disabled = false;
  }
}

function setUploading(value, filename = "") {
  uploading = value;
  elements.choose.disabled = value;
  elements.input.disabled = value;
  elements.transfer.hidden = !value;
  elements.zone.classList.toggle("is-uploading", value);
  elements.zone.setAttribute("aria-busy", String(value));
  elements.title.textContent = value ? "Sending your model…" : "Drop your model here";
  elements.hint.textContent = value ? filename : "One XML file, up to 20 MiB";
}

async function upload(file) {
  if (uploading) return;
  showError(elements.uploadError, "");
  elements.message.textContent = "";
  if (!file || !/\.xml$/i.test(file.name)) {
    showError(elements.uploadError, "Choose an ArchiMate Model Exchange .xml file. In Archi, export your model as Open Exchange XML first.");
    return;
  }
  if (file.size === 0 || file.size > 20 * 1024 * 1024) {
    showError(elements.uploadError, file.size === 0 ? "This file is empty. Choose an exported model with content." : "This file is larger than 20 MiB. Choose a smaller model export.");
    return;
  }
  setUploading(true, file.name);
  elements.message.textContent = `Uploading ${file.name}…`;
  try {
    const job = await request("/api/imports", {
      method: "POST",
      headers: { "Content-Type": "application/xml", "X-Filename": encodeURIComponent(file.name) },
      body: file,
    });
    saveJob(job, true);
    elements.message.textContent = `${file.name} uploaded. Follow its progress below.`;
    render();
    schedulePoll(300);
  } catch (error) {
    elements.message.textContent = "";
    showError(elements.uploadError, error.message);
  } finally {
    setUploading(false);
    elements.input.value = "";
  }
}

elements.choose.addEventListener("click", () => elements.input.click());
elements.input.addEventListener("change", () => upload(elements.input.files[0]));
elements.refresh.addEventListener("click", refresh);
elements.zone.addEventListener("dragenter", event => {
  event.preventDefault();
  dragDepth += 1;
  if (!uploading) elements.zone.classList.add("is-dragging");
});
elements.zone.addEventListener("dragover", event => {
  event.preventDefault();
  if (event.dataTransfer) event.dataTransfer.dropEffect = uploading ? "none" : "copy";
});
elements.zone.addEventListener("dragleave", event => {
  event.preventDefault();
  dragDepth = Math.max(0, dragDepth - 1);
  if (dragDepth === 0) elements.zone.classList.remove("is-dragging");
});
elements.zone.addEventListener("drop", event => {
  event.preventDefault();
  dragDepth = 0;
  elements.zone.classList.remove("is-dragging");
  if (uploading) return;
  const files = event.dataTransfer?.files;
  if (files?.length !== 1) {
    showError(elements.uploadError, "Drop one XML file at a time. You can add another as soon as the upload finishes.");
    return;
  }
  upload(files[0]);
});

// Prevent accidentally navigating away when a file misses the drop area.
window.addEventListener("dragover", event => {
  if (event.dataTransfer?.types.includes("Files")) event.preventDefault();
});
window.addEventListener("drop", event => {
  if (event.dataTransfer?.types.includes("Files")) event.preventDefault();
});
window.addEventListener("online", () => { refresh(); schedulePoll(100); });
document.addEventListener("visibilitychange", () => {
  if (!document.hidden) schedulePoll(100);
});

refresh();
