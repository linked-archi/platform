#!/usr/bin/env node

import assert from "node:assert/strict";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath } from "node:url";

const project = path.dirname(path.dirname(fileURLToPath(import.meta.url)));
const require = createRequire(import.meta.url);
const localPlaywright = path.join(project, ".local/browser/node_modules/playwright");
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || (existsSync(localPlaywright) ? localPlaywright : "playwright"));
const base = process.argv[2];
assert(base && /^http:\/\/(127\.0\.0\.1|localhost):\d+$/.test(base), "Provide the isolated upload-proof URL.");
const evidence = path.resolve(process.argv[3] || path.join(project, ".local/browser/views"));
mkdirSync(evidence, { recursive: true });
const installedChrome = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const executablePath = process.env.BROWSER_EXECUTABLE || (existsSync(installedChrome) ? installedChrome : undefined);
const browser = await chromium.launch({ headless: true, ...(executablePath ? { executablePath } : {}) });
const checks = [];
const pageErrors = [];

try {
  const page = await browser.newPage({ viewport: { width: 1440, height: 1050 } });
  page.on("pageerror", error => pageErrors.push(error.message));
  page.setDefaultTimeout(15_000);
  const response = await page.request.get(`${base}/api/imports`);
  assert.equal(response.status(), 200);
  const imports = (await response.json()).imports;
  const jobNamed = filename => {
    const job = imports.find(candidate => candidate.filename === filename && candidate.status === "ready");
    assert(job, `The retained upload proof needs a ready ${filename} import.`);
    return job;
  };
  const sample = jobNamed("capability-demo.xml");
  const empty = jobNamed("no-capabilities.xml");
  const cyclic = jobNamed("cyclic-capabilities.xml");
  const cardFor = job => page.locator(`[aria-labelledby="import-${job.id}"]`);
  const graphNodes = () => page.locator("#relationship-graph .graph-node");
  const graphEdges = () => page.locator("#relationship-graph .graph-edge");

  async function openView(job, view) {
    await cardFor(job).locator(`[data-explore="${view}"]`).click();
    await page.locator("#explorer-content").waitFor({ state: "visible" });
    await page.waitForFunction(expected => document.querySelector("#explorer-model")?.textContent === expected, job.filename);
    await page.locator(view === "graph" ? "#graph-panel" : "#capabilities-panel").waitFor({ state: "visible" });
  }

  async function assertCount(locator, count) {
    await locator.first().waitFor({ state: "attached" });
    assert.equal(await locator.count(), count);
  }

  await page.goto(base);
  await page.locator("#list-status").waitFor({ state: "hidden" });
  assert.equal((await page.request.get(`${base}/views.js`)).status(), 200);
  for (const failed of imports.filter(job => job.status === "failed")) {
    assert.equal(await cardFor(failed).locator("[data-explore]").count(), 0);
  }
  await openView(sample, "graph");
  await assertCount(graphNodes(), 5);
  await assertCount(graphEdges(), 4);
  checks.push("Converter-backed five-node graph, four directed qualified relationships and failed-import controls");

  const portal = graphNodes().filter({ hasText: "Commerce portal" });
  await portal.click();
  assert.match(await page.locator("#element-detail").textContent(), /Commerce portal/);
  assert.match(await page.locator("#element-detail").textContent(), /ApplicationComponent/);
  assert.match(await page.locator("#element-detail").textContent(), /portal/);
  await page.locator("#model-search").fill("Billing");
  await assertCount(graphNodes(), 1);
  await page.locator("#clear-model-filters").click();
  await assertCount(graphNodes(), 5);
  await page.locator("#model-type").selectOption({ label: "ApplicationComponent" });
  await assertCount(graphNodes(), 1);
  await page.locator("#clear-model-filters").click();
  await assertCount(graphNodes(), 5);
  await page.locator("#zoom-in").click();
  await page.locator("#zoom-out").click();
  await page.locator("#reset-graph").click();
  await page.locator("#explorer").screenshot({ path: path.join(evidence, "relationship-graph-desktop.png") });
  checks.push("Isolated portal selection, identity/type details, search, type filtering and graph controls");

  await page.locator("#graph-tab").focus();
  await page.keyboard.press("ArrowRight");
  await page.locator("#capabilities-panel").waitFor({ state: "visible" });
  assert.equal(await page.locator("#capabilities-tab").getAttribute("aria-selected"), "true");
  const customer = page.locator("#capability-map .capability-title").filter({ hasText: "Customer information management" });
  await customer.first().click();
  const details = await page.locator("#element-detail").textContent();
  assert.match(details, /Customer information management/);
  assert.match(details, /Billing/);
  assert.match(details, /Order fulfilment/);
  assert.doesNotMatch(await page.locator("#capability-map").textContent(), /Commerce portal/);
  await page.locator("#explorer").screenshot({ path: path.join(evidence, "capability-map-desktop.png") });
  checks.push("Keyboard tab switching and shared capability with both real parents");

  await openView(empty, "capabilities");
  await page.locator("#view-empty").waitFor({ state: "visible" });
  assert.match(await page.locator("#view-empty").textContent(), /no.*capabilit/i);
  await openView(cyclic, "capabilities");
  await page.locator("#view-warnings").waitFor({ state: "visible" });
  assert.match(await page.locator("#view-warnings").textContent(), /cycl/i);
  assert.match(await page.locator("#capability-map").textContent(), /Commerce/);
  assert.match(await page.locator("#capability-map").textContent(), /Customer information management/);
  checks.push("Actual converter-backed empty capability state and cycle warning without hiding the concepts");

  await openView(sample, "graph");
  await page.setViewportSize({ width: 390, height: 844 });
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), "Mobile page overflows.");
  await page.locator("#explorer").screenshot({ path: path.join(evidence, "relationship-graph-mobile.png") });
  await page.locator("#capabilities-tab").click();
  await page.locator("#capabilities-panel").waitFor({ state: "visible" });
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), "Mobile capability view overflows.");
  await page.locator("#explorer").screenshot({ path: path.join(evidence, "capability-map-mobile.png") });
  await page.setViewportSize({ width: 1440, height: 1050 });
  checks.push("Graph and capability map responsive layouts at a 390-pixel viewport");

  const fixture = readFileSync(path.join(project, "fixtures/capability-demo.xml"), "utf8");
  const hostileLabel = "<img src=x onerror=window.linkedArchiInjected=true>";
  const hostileModel = fixture.replace(
    ">Commerce portal</name>",
    ">&lt;img src=x onerror=window.linkedArchiInjected=true&gt;</name>",
  );
  const uploadResponse = page.waitForResponse(candidate => candidate.url() === `${base}/api/imports`
    && candidate.request().method() === "POST");
  await page.locator("#file-input").setInputFiles({
    name: "untrusted-label.xml", mimeType: "application/xml", buffer: Buffer.from(hostileModel),
  });
  const uploaded = await uploadResponse;
  assert.equal(uploaded.status(), 202);
  const untrusted = await uploaded.json();
  await page.waitForFunction(identifier => document.querySelector(`[aria-labelledby="import-${identifier}"]`)?.dataset.status === "ready",
    untrusted.id, { timeout: 180_000 });
  await openView(untrusted, "graph");
  await assertCount(graphNodes(), 5);
  const uploadedProjection = await (await page.request.get(`${base}/api/imports/${untrusted.id}/graph`)).json();
  assert.equal(uploadedProjection.nodes.find(node => node.sourceId === "portal").label, hostileLabel);
  const hostileNode = graphNodes().filter({ hasText: hostileLabel });
  await hostileNode.click();
  assert((await page.locator("#element-detail").textContent()).includes(hostileLabel));
  assert.equal(await page.locator("#explorer img").count(), 0);
  assert.equal(await page.evaluate(() => window.linkedArchiInjected), undefined);
  checks.push("Real browser upload and converter-derived hostile label rendered as text, not HTML");

  await page.locator("#close-explorer").click();
  await page.locator("#explorer").waitFor({ state: "hidden" });
  await page.reload();
  await cardFor(sample).waitFor();
  await openView(sample, "graph");
  await assertCount(graphNodes(), 5);
  assert.match(await page.locator("#relationship-graph").textContent(), /Commerce portal/);
  assert.doesNotMatch(await page.locator("#relationship-graph").textContent(), /linkedArchiInjected|Revised/);
  assert.deepEqual(pageErrors, []);
  checks.push("Close/reload/reopen and original import isolation after another browser upload");
  writeFileSync(path.join(evidence, "result.json"), JSON.stringify({
    passed: true, base, browser: await browser.version(), importId: sample.id, checks, pageErrors,
  }, null, 2) + "\n");
  console.log(`PASS: ${checks.length} real-browser visualization checks. Evidence: ${evidence}`);
} finally {
  await browser.close();
}
