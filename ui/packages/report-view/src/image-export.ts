import { escapeHtml } from '@linked.archi/view-contracts';

/** The visible result of a report. Cards use their laid-out positions in the shared renderer. */
export type ReportImageSource = SVGSVGElement | HTMLTableElement | readonly HTMLElement[];

export interface ReportImageContext {
  readonly title: string;
  readonly captions: readonly string[];
  readonly evidence: object;
}

export interface ReportImage {
  readonly svg: string;
  readonly width: number;
  readonly height: number;
}

interface Drawing {
  width: number;
  height: number;
  content: string;
}

const padding = 20;
const cellPadding = 8;
const ink = '#1b2c3d';
const muted = '#52677b';
const line = '#dce5ee';
const header = '#f5f7fb';
const svgNamespace = 'http://www.w3.org/2000/svg';

const elements = new Set(['g', 'path', 'line', 'rect', 'circle', 'ellipse', 'polyline', 'polygon', 'text', 'tspan', 'title', 'desc']);
const geometry = [
  'x', 'y', 'x1', 'y1', 'x2', 'y2', 'dx', 'dy', 'cx', 'cy', 'r', 'rx', 'ry', 'width', 'height', 'd', 'points',
  'transform', 'text-anchor', 'dominant-baseline', 'vector-effect',
];
const presentation = ['fill', 'stroke', 'stroke-width', 'stroke-linecap', 'stroke-linejoin', 'stroke-dasharray',
  'opacity', 'fill-opacity', 'stroke-opacity', 'font-size', 'font-weight'];
const xml = (value: string) => escapeHtml(value.replace(
  /[^\u0009\u000a\u000d\u0020-\ud7ff\ue000-\ufffd\u{10000}-\u{10ffff}]/gu, '\ufffd',
));
const round = (value: number) => Math.round(value * 100) / 100;
const clean = (element: HTMLElement) => element.innerText.trim();

function graphicNode(node: Element): string {
  if (node.namespaceURI !== svgNamespace || !elements.has(node.localName)) return '';
  if (node.localName === 'title' || node.localName === 'desc') {
    return `<${node.localName}>${xml(node.textContent ?? '')}</${node.localName}>`;
  }
  let attributes = '';
  for (const name of geometry) {
    const value = node.getAttribute(name);
    if (value !== null) attributes += ` ${name}="${xml(value)}"`;
  }
  const style = getComputedStyle(node);
  for (const name of presentation) {
    const value = style.getPropertyValue(name).trim();
    // The exported SVG contains concrete paint and geometry, including theme colours.
    if (value && !value.includes('url(')) attributes += ` ${name}="${xml(value)}"`;
  }
  const content = [...node.childNodes].map(child => child.nodeType === Node.TEXT_NODE
    ? xml(child.textContent ?? '')
    : child instanceof Element ? graphicNode(child) : '').join('');
  return `<${node.localName}${attributes}>${content}</${node.localName}>`;
}

function drawChart(svg: SVGSVGElement, x: number, y: number, width: number, height: number): string {
  const view = svg.viewBox.baseVal;
  const [left, top, viewWidth, viewHeight] = view.width > 0 && view.height > 0
    ? [view.x, view.y, view.width, view.height] : [0, 0, width, height];
  const background = getComputedStyle(svg).backgroundColor;
  return `<svg x="${round(x)}" y="${round(y)}" width="${round(width)}" height="${round(height)}"
    viewBox="${left} ${top} ${viewWidth} ${viewHeight}" preserveAspectRatio="${xml(svg.getAttribute('preserveAspectRatio') ?? 'xMidYMid meet')}">
    <rect x="${left}" y="${top}" width="${viewWidth}" height="${viewHeight}" fill="${xml(background)}"/>
    ${[...svg.children].map(graphicNode).join('')}</svg>`;
}

function rectangle(x: number, y: number, width: number, height: number, fill: string, radius = 0): string {
  return `<rect x="${round(x)}" y="${round(y)}" width="${round(width)}" height="${round(height)}" rx="${radius}" fill="${xml(fill)}" stroke="${line}"/>`;
}

function label(x: number, y: number, text: string, size: number, color: string, weight = 400): string {
  return `<text x="${round(x)}" y="${round(y)}" font-size="${round(size)}" font-weight="${weight}" fill="${xml(color)}">${xml(text)}</text>`;
}

function wrap(text: string, context: CanvasRenderingContext2D, limit: number): string[] {
  const lines: string[] = [];
  const fits = (value: string) => context.measureText(value).width <= limit;
  for (const paragraph of text.split(/\r?\n/)) {
    let current = '';
    for (const word of paragraph.trim().split(/\s+/).filter(Boolean)) {
      const candidate = current ? current + ' ' + word : word;
      if (fits(candidate)) {
        current = candidate;
        continue;
      }
      if (current) lines.push(current);
      current = '';
      if (fits(word)) {
        current = word;
        continue;
      }
      for (const character of word) {
        if (current && !fits(current + character)) {
          lines.push(current);
          current = '';
        }
        current += character;
      }
    }
    if (current) lines.push(current);
  }
  return lines;
}

function labelLines(x: number, y: number, lines: readonly string[], size: number, step: number, color: string, weight = 400): string {
  return lines.map((text, i) => label(x, y + size + i * step, text, size, color, weight)).join('');
}

function tableDrawing(table: HTMLTableElement, context: CanvasRenderingContext2D): Drawing {
  const bounds = table.getBoundingClientRect();
  let y = 0;
  const content: string[] = [];
  for (const row of table.rows) {
    const cells = [...row.cells].map(cell => {
      const box = cell.getBoundingClientRect();
      const heading = cell.tagName === 'TH';
      const chart = cell.querySelector('svg');
      context.font = `${heading ? 650 : 400} 13px system-ui, sans-serif`;
      const lines = wrap(clean(cell), context, Math.max(1, box.width - 2 * cellPadding));
      return { x: box.left - bounds.left, width: box.width, heading, lines, chart };
    });
    // Keep the column spans of the rendered matrix and allow long RDF values to wrap in each cell.
    const height = 2 * cellPadding + Math.max(18, ...cells.map(cell => cell.lines.length * 18 + (cell.chart ? 16 : 0)));
    for (const { x, width, heading, lines, chart } of cells) {
      content.push(rectangle(x, y, width, height, heading ? header : '#ffffff'));
      content.push(labelLines(x + cellPadding, y + cellPadding, lines, 13, 18, ink, heading ? 650 : 400));
      if (chart) content.push(drawChart(chart, x + cellPadding, y + cellPadding + lines.length * 18,
        Math.max(1, width - 2 * cellPadding), 14));
    }
    y += height;
  }
  return { width: bounds.width, height: y, content: content.join('') };
}

function cardDrawing(cards: readonly HTMLElement[], context: CanvasRenderingContext2D): Drawing {
  const items = cards.map(element => ({ element, bounds: element.getBoundingClientRect() }));
  const left = Math.min(...items.map(({ bounds }) => bounds.left));
  const top = Math.min(...items.map(({ bounds }) => bounds.top));
  const width = Math.max(...items.map(({ bounds }) => bounds.right)) - left;
  const height = Math.max(...items.map(({ bounds }) => bounds.bottom)) - top;
  const content = items.map(({ element, bounds }) => {
    const x = bounds.left - left, y = bounds.top - top;
    const title = clean(element);
    const style = getComputedStyle(element);
    context.font = '13px system-ui, sans-serif';
    const lines = wrap(title, context, Math.max(1, bounds.width - 2 * cellPadding));
    const step = Math.min(17, (bounds.height - 2 * cellPadding) / Math.max(1, lines.length));
    return `<g><title>${xml(title)}</title>${rectangle(x, y, bounds.width, bounds.height, style.backgroundColor, 5)}
      ${labelLines(x + cellPadding, y + cellPadding, lines, Math.min(13, step), step, style.color)}</g>`;
  }).join('');
  return { width, height, content };
}

export function renderReportImage(source: ReportImageSource, options: ReportImageContext): ReportImage {
  const context = document.createElement('canvas').getContext('2d');
  if (!context) throw new Error('The browser cannot render the report image.');
  let drawing: Drawing;
  if (source instanceof SVGSVGElement) {
    const { width, height } = source.viewBox.baseVal;
    drawing = { width, height, content: drawChart(source, 0, 0, width, height) };
  } else if (source instanceof HTMLTableElement) {
    drawing = tableDrawing(source, context);
  } else {
    drawing = cardDrawing(source, context);
  }
  if (![drawing.width, drawing.height].every(value => Number.isFinite(value) && value > 0)) {
    throw new Error('The report image has no visible result.');
  }

  const width = Math.ceil(Math.max(600, drawing.width + 2 * padding));
  const textWidth = width - 2 * padding;
  context.font = '650 22px system-ui, sans-serif';
  const heading = wrap(options.title, context, textWidth);
  context.font = '13px system-ui, sans-serif';
  const captions = options.captions.flatMap(caption => wrap(caption, context, textWidth));
  const captionTop = padding + heading.length * 28 + 4;
  const graphicTop = captionTop + captions.length * 18 + padding;
  const height = Math.ceil(graphicTop + drawing.height + padding);
  const svg = `<svg xmlns="${svgNamespace}" width="${width}" height="${height}" viewBox="0 0 ${width} ${height}" font-family="system-ui, sans-serif">
    <title>${xml(options.title)}</title><metadata>${xml(JSON.stringify(options.evidence))}</metadata>
    <rect width="${width}" height="${height}" fill="#ffffff"/>
    ${labelLines(padding, padding, heading, 22, 28, ink, 650)}
    ${labelLines(padding, captionTop, captions, 13, 18, muted)}
    <g transform="translate(${padding} ${graphicTop})">${drawing.content}</g></svg>`;
  return { svg, width, height };
}

export async function rasterizeReportImage({ svg, width, height }: ReportImage): Promise<Blob> {
  const scale = Math.min(2, 8192 / Math.max(width, height), Math.sqrt(16_000_000 / (width * height)));
  const canvas = document.createElement('canvas');
  canvas.width = Math.max(1, Math.floor(width * scale));
  canvas.height = Math.max(1, Math.floor(height * scale));
  const context = canvas.getContext('2d');
  if (!context) throw new Error('The browser cannot render the report image.');
  // The standalone SVG carries no network resources. The strict host allows data images.
  const image = new Image();
  image.src = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(svg);
  await image.decode();
  context.drawImage(image, 0, 0, canvas.width, canvas.height);
  return new Promise((resolve, reject) => {
    canvas.toBlob(blob => blob ? resolve(blob) : reject(new Error('The browser could not create the PNG.')), 'image/png');
  });
}
