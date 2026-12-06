export interface LayoutBox { id: string; x: number; y: number; width: number; height: number }
/** Separate sibling rectangles after layout, preserving local structure where possible. */
export function separateBoxes(input: LayoutBox[], gap = 16): LayoutBox[] {
  const boxes = input.map(b => ({ ...b }));
  for (let pass = 0; pass < 80; pass++) {
    let hits = 0;
    for (let i = 0; i < boxes.length; i++) for (let j = i + 1; j < boxes.length; j++) {
      const a = boxes[i], b = boxes[j], dx = b.x - a.x, dy = b.y - a.y;
      const ox = (a.width + b.width) / 2 + gap - Math.abs(dx), oy = (a.height + b.height) / 2 + gap - Math.abs(dy);
      if (ox <= 0 || oy <= 0) continue;
      hits++;
      if (ox < oy) { const shift = (ox + 0.1) / 2 * (dx < 0 ? -1 : 1); a.x -= shift; b.x += shift; }
      else { const shift = (oy + 0.1) / 2 * (dy < 0 ? -1 : 1); a.y -= shift; b.y += shift; }
    }
    if (!hits) return boxes;
  }
  // A bounded, deterministic sweep resolves even coincident/highly constrained
  // inputs. Already placed rectangles stay fixed; only a colliding row moves down.
  const placed: LayoutBox[] = [];
  for (const b of [...boxes].sort((a, b) => a.y - b.y || a.id.localeCompare(b.id))) {
    for (let tries = 0; tries <= placed.length; tries++) {
      const hits = placed.filter(a => Math.abs(a.x - b.x) < (a.width + b.width) / 2 + gap && Math.abs(a.y - b.y) < (a.height + b.height) / 2 + gap);
      if (!hits.length) break;
      b.y = Math.max(...hits.map(a => a.y + a.height / 2 + b.height / 2 + gap + 0.1));
    }
    placed.push(b);
  }
  return boxes;
}
