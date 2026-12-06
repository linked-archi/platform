import type { Core } from 'cytoscape';
import { escapeHtml as h, type Evidence } from '@linked.archi/view-contracts';

function number(value: number) {
  if (!Number.isFinite(value)) throw new Error('Graph contains an invalid position.');
  return String(Math.round(value * 100) / 100);
}
function point(p: { x: number; y: number }) { return `${number(p.x)} ${number(p.y)}`; }

// Serialize only shapes and text that this module owns. No SVG extension or
// arbitrary template evaluation is needed; the current Cytoscape geometry is used.
export function graphSvg(cy: Core, evidence: Evidence, labels: boolean): string {
  const box = cy.elements().boundingBox(), pad = 40;
  if (!cy.nodes().length) throw new Error('There are no visible entities to export.');
  const edges = cy.edges().map(edge => {
    const source = edge.sourceEndpoint(), target = edge.targetEndpoint(), controls = edge.controlPoints() ?? [];
    let path = `M ${point(source)}`;
    for (let i = 0; i < controls.length; i++) {
      const next = controls[i + 1];
      const end = next ? { x: (controls[i].x + next.x) / 2, y: (controls[i].y + next.y) / 2 } : target;
      path += ` Q ${point(controls[i])} ${point(end)}`;
    }
    if (!controls.length) path += ` L ${point(target)}`;
    const middle = edge.midpoint();
    return `<g data-iri="${h(edge.data('iri'))}" data-display-id="${h(edge.id())}" data-members="${h(JSON.stringify(edge.data('members') ?? [edge.data('iri')]))}"><title>${h(edge.data('label'))} · ${h(edge.data('iri'))}</title><path d="${path}" fill="none" stroke="#8a9bae" stroke-width="1.6" marker-end="url(#arrow)"/>${labels && !edge.hasClass('labels-hidden') ? `<text x="${number(middle.x)}" y="${number(middle.y - 6)}" text-anchor="middle" font-size="11" fill="#475569" paint-order="stroke" stroke="#fff" stroke-width="4">${h(edge.data('label'))}</text>` : ''}</g>`;
  }).join('');
  const nodeSvg = (node: ReturnType<Core['nodes']>[number]) => {
    const position = node.position(), label = String(node.data('label'));
    const width = node.isParent() ? node.outerWidth() : node.width(), height = node.isParent() ? node.outerHeight() : node.height(), compact = node.hasClass('compact');
    const style = `fill="${h(node.style('background-color'))}" fill-opacity="${node.isParent() ? 0.12 : 1}" stroke="${h(node.style('border-color'))}" stroke-width="${node.selected() ? 3 : 1.5}"`;
    const shape = compact ? `<ellipse rx="${number(width / 2)}" ry="${number(height / 2)}" ${style}/>`
      : `<rect x="${number(-width / 2)}" y="${number(-height / 2)}" width="${number(width)}" height="${number(height)}" rx="9" ${style}/>`;
    const lines = String(node.data('displayLabel') ?? label).split('\n');
    const text = node.hasClass('labelled') || node.isParent() ? lines.map((line, i) => `<text x="${number(compact ? width / 2 + 7 : 0)}" y="${number((node.isParent() ? -height / 2 - 14 : 0) + (i - (lines.length - 1) / 2) * 15 + 4)}" text-anchor="${compact ? 'start' : 'middle'}" font-size="${compact ? 11 : 12}" fill="#101f2e" paint-order="stroke" stroke="#fff" stroke-width="${compact ? 3 : 0}">${h(line)}</text>`).join('') : '';
    return `<g data-iri="${h(node.data('iri'))}" data-display-id="${h(node.id())}" opacity="${node.hasClass('dimmed') ? 0.12 : 1}" transform="translate(${point(position)})"><title>${h(label)} · ${h(node.data('type'))} · ${h(node.data('iri'))}</title>${shape}${text}</g>`;
  };
  const parents = cy.nodes(':parent').sort((a, b) => a.ancestors().length - b.ancestors().length).map(nodeSvg).join('');
  const nodes = cy.nodes(':childless').map(nodeSvg).join('');
  const width = box.w + pad * 2, height = box.h + pad * 2 + 35;
  return `<svg xmlns="http://www.w3.org/2000/svg" width="${number(width)}" height="${number(height)}" viewBox="${number(box.x1 - pad)} ${number(box.y1 - pad)} ${number(width)} ${number(height)}" font-family="system-ui,sans-serif"><metadata>${h(JSON.stringify(evidence))}</metadata><rect x="${number(box.x1 - pad)}" y="${number(box.y1 - pad)}" width="${number(width)}" height="${number(height)}" fill="#fff"/><defs><marker id="arrow" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="7" markerHeight="7" orient="auto"><path d="M0 0L10 5L0 10Z" fill="#8a9bae"/></marker></defs>${parents}${edges}${nodes}<text x="${number(box.x1)}" y="${number(box.y2 + 40)}" font-size="11" fill="#475569">${h(evidence.synthetic ? 'Synthetic example' : evidence.datasetId)} · ${h(evidence.revision)}${evidence.truncated ? ' · Partial projection' : ''}</text></svg>`;
}

export async function graphPng(cy: Core, evidence: Evidence): Promise<Blob> {
  if (!cy.nodes().length) throw new Error('There are no visible entities to export.');
  const image = new Image();
  image.src = cy.png({ full: true, bg: '#ffffff', maxWidth: 2800, maxHeight: 1800 });
  await image.decode();
  const canvas = document.createElement('canvas'); canvas.width = Math.max(640, image.width); canvas.height = image.height + 60;
  const context = canvas.getContext('2d');
  if (!context) throw new Error('Image export is unavailable in this browser.');
  context.fillStyle = '#ffffff'; context.fillRect(0, 0, canvas.width, canvas.height); context.drawImage(image, 0, 0);
  context.fillStyle = '#475569'; context.font = '14px sans-serif';
  context.fillText(`${evidence.synthetic ? 'Synthetic example' : evidence.datasetId} · ${evidence.revision}${evidence.truncated ? ' · Partial projection' : ''}`, 16, image.height + 25, canvas.width - 32);
  context.fillText('Generated relationship view · positions are presentation only', 16, image.height + 46, canvas.width - 32);
  return new Promise((resolve, reject) => canvas.toBlob(blob => blob ? resolve(blob) : reject(new Error('Image export failed.')), 'image/png'));
}
