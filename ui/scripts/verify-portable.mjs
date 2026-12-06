import assert from 'node:assert/strict';
import { cp, mkdir, readFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { spawn, execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';
const root = fileURLToPath(new URL('..', import.meta.url)), platform = fileURLToPath(new URL('../..', import.meta.url));
const out = `${root}/test-results/portable`;
await mkdir(out, { recursive: true });
await cp(`${root}/apps/explorer-static/dist`, out, { recursive: true });
execFileSync(process.env.PYTHON ?? 'python3', ['-m','linked_archi_graph','--data','fixtures/portable-graph.ttl','--out',out,'--dataset-id','portable-example','--revision','v1','--synthetic'], { cwd: platform, env: { ...process.env, PYTHONPATH: `${platform}/projectors/graph-projector/src` } });
const graph = JSON.parse(await readFile(`${out}/graph.json`)), details = JSON.parse(await readFile(`${out}/details.json`));
const servers = [
  spawn(process.env.PYTHON ?? 'python3', ['-m','http.server','5187','--bind','127.0.0.1','--directory',out], { stdio: 'pipe' }),
  spawn(process.execPath,['node_modules/vite/bin/vite.js','--config','apps/portal/vite.config.ts','--port','5186'], { cwd: root, env: { ...process.env, LINKED_ARCHI_VITE_CACHE_DIR: `${root}/node_modules/.vite-portable-test` }, stdio: 'pipe' })
];
let logs = ''; for (const s of servers) { s.stdout.on('data', b => { logs += b; }); s.stderr.on('data', b => { logs += b; }); }
let browser;
const ex = 'https://example.org/portable/';
try {
  for (const port of [5187,5186]) {
    let ready = false;
    for (let i=0;i<100;i++) { if (servers.some(s=>s.exitCode!==null)) throw new Error(logs); try { if ((await fetch(`http://127.0.0.1:${port}`)).ok) { ready = true; break; } } catch {} await new Promise(r=>setTimeout(r,100)); }
    assert(ready, 'Test server did not start');
  }
  const chrome = '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
  browser = await chromium.launch({ headless:true, executablePath: process.env.BROWSER_EXECUTABLE ?? (existsSync(chrome) ? chrome : undefined) });
  const page = await browser.newPage({ viewport:{width:1440,height:1000}, acceptDownloads:true });
  const errors = [], requests = [];
  page.on('pageerror', e=>errors.push(e.message)); page.on('request', r=>requests.push(r.url()));
  await page.goto('http://127.0.0.1:5187/');
  await page.waitForFunction(()=>document.querySelector('#canvas')?._cyreg?.cy?.nodes().length===4);
  await page.selectOption('#focus', ex+'catalog');
  await page.selectOption('#mode','impact');
  await page.waitForFunction(()=>document.querySelector('#canvas')._cyreg.cy.nodes().length===2);
  await page.selectOption('#focus',''); await page.selectOption('#mode','neighbourhood');
  await page.check('#nest');
  await page.evaluate(iri=>document.querySelector('#canvas')._cyreg.cy.nodes().filter(n=>n.data('iri')===iri).emit('tap'),ex+'group');
  await page.click('#collapse');
  await page.waitForFunction(()=>document.querySelector('#canvas')._cyreg.cy.nodes().length===2);
  const collapsed = await page.evaluate(()=>document.querySelector('#canvas')._cyreg.cy.edges().map(e=>e.data('members')));
  assert.equal(collapsed.flat().length,3);
  await page.click('#expand');
  await page.uncheck('#nest'); await page.selectOption('#view',ex+'diagram'); await page.selectOption('#layout','original');
  await page.waitForFunction(()=>document.querySelector('#canvas')._cyreg.cy.nodes().length===3);
  const positions = await page.evaluate(()=>document.querySelector('#canvas')._cyreg.cy.nodes().map(n=>({id:n.id(),iri:n.data('iri'),p:n.position()})));
  assert.deepEqual(positions.find(n=>n.id==='n:'+ex+'catalog-left').p,{x:95,y:60});
  assert.deepEqual(positions.find(n=>n.id==='n:'+ex+'catalog-right').p,{x:575,y:60});
  await page.evaluate(iri=>document.querySelector('#canvas')._cyreg.cy.nodes().filter(n=>n.data('iri')===iri).first().emit('tap'),ex+'catalog');
  await page.waitForFunction(()=>document.querySelector('#description').textContent==='Synthetic catalog service.');
  assert.equal(await page.locator('#canvas').evaluate(el=>el._cyreg.cy.nodes(':selected').length),2);
  const downloaded = page.waitForEvent('download'); await page.click('#svg');
  const stream = await (await downloaded).createReadStream(); const chunks=[]; for await (const chunk of stream) chunks.push(chunk); const svg = Buffer.concat(chunks).toString();
  assert(svg.includes('data-display-id="n:'+ex+'catalog-left"')); assert(svg.includes('data-display-id="n:'+ex+'catalog-right"'));
  await page.click('#filters'); assert(await page.locator('#controls').isHidden());
  assert(await page.locator('#canvas').evaluate(el=>el.getBoundingClientRect().width>innerWidth*.95));
  await page.waitForFunction(() => { const el = document.querySelector('#canvas'), cy = el._cyreg.cy; return cy.width() === el.clientWidth && [...el.querySelectorAll('canvas')].every(c => c.getBoundingClientRect().width === el.clientWidth); });
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  await page.waitForFunction(() => {
    const el = document.querySelector('#canvas'), cy = el._cyreg.cy;
    return cy.nodes().some(n => {
      const p = n.renderedPosition(); if (p.x < 0 || p.y < 0 || p.x >= cy.width() || p.y >= cy.height()) return false;
      return [...el.querySelectorAll('canvas')].some(canvas => {
        const box = canvas.getBoundingClientRect();
        return box.width && box.height && canvas.getContext('2d')?.getImageData(Math.floor(p.x * canvas.width / box.width), Math.floor(p.y * canvas.height / box.height), 1, 1).data[3] > 0;
      });
    });
  });
  await page.screenshot({path:`${out}/static-source-view.png`});
  assert(requests.every(url=>url.startsWith('http://127.0.0.1:5187/')), 'Static viewer must use only local bundled assets and snapshot files');
  await page.route('**/details.json',route=>route.fulfill({contentType:'application/json',body:JSON.stringify({...details,snapshotId:'stale'})}));
  await page.reload(); await page.locator('#error').filter({hasText:'different snapshot'}).waitFor();
  await page.goto('http://127.0.0.1:5186/');
  await page.getByLabel('Open graph snapshot',{exact:true}).setInputFiles([`${out}/graph.json`,`${out}/details.json`]);
  await page.getByLabel('Source view',{exact:true}).selectOption(ex+'diagram');
  await page.getByLabel('Graph layout',{exact:true}).selectOption('original');
  await page.waitForFunction(()=>document.querySelector('.cytoscape-canvas')?._cyreg?.cy?.nodes().length===3);
  assert.equal(await page.locator('.cytoscape-canvas').evaluate(el=>el._cyreg.cy.edges().length),2);
  await page.getByRole('button',{name:'Re-layout',exact:true}).click();
  assert.deepEqual(await page.locator('.cytoscape-canvas').evaluate((el,id)=>el._cyreg.cy.getElementById(id).position(),'n:'+ex+'catalog-left'),{x:95,y:60});
  await page.screenshot({path:`${out}/vue-source-view.png`,fullPage:true});
  await page.getByRole('navigation').getByRole('button',{name:/Workspace/}).click();
  await page.getByLabel('Open graph snapshot',{exact:true}).setInputFiles([{name:'graph.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify(graph))},{name:'details.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify({...details,snapshotId:'stale'}))}]);
  await page.getByRole('alert').filter({hasText:'different snapshot'}).waitFor();
  assert.deepEqual(errors,[]);
  console.log('Portable graph verification passed: RDF projector → static files → shared renderer; Vue snapshot import; source occurrences, collapse, impact, deferred details, stale-pair rejection and SVG identity.');
} finally { await browser?.close(); for (const server of servers) server.kill('SIGTERM'); }
