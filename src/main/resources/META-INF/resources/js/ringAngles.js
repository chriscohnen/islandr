// Where things sit on a ring around the hub. Pure functions, no Vue, so
// scripts/ring-angles.test.mjs can run them under plain node.

export function angleAt(index, total, startDeg = -90) {
  const start = (startDeg * Math.PI) / 180;
  return start + (2 * Math.PI * index) / Math.max(total, 1);
}

/**
 * Angles for `n` items on a ring, placed in the arcs the `obstacles`
 * ({angle, half}) leave free — each arc gets a share of the items in
 * proportion to its length, spread evenly inside it. Returned in reading
 * order, clockwise from the upper left, so a sorted list stays sorted on
 * screen. Falls back to an even spread when the obstacles cover everything.
 */
export function freeArcAngles(n, obstacles, startDeg = -135) {
  if (n === 0) return [];
  const TAU = 2 * Math.PI;
  const norm = (a) => ((a % TAU) + TAU) % TAU;
  const blocked = [];
  for (const o of obstacles) {
    const s = norm(o.angle - o.half);
    const e = s + 2 * o.half;
    if (e <= TAU) blocked.push([s, e]);
    else { blocked.push([s, TAU]); blocked.push([0, e - TAU]); }
  }
  blocked.sort((a, b) => a[0] - b[0]);
  const merged = [];
  for (const b of blocked) {
    const last = merged[merged.length - 1];
    if (last && b[0] <= last[1]) last[1] = Math.max(last[1], b[1]);
    else merged.push([...b]);
  }
  const free = [];
  let cur = 0;
  for (const [s, e] of merged) {
    if (s > cur) free.push([cur, s]);
    cur = Math.max(cur, e);
  }
  if (cur < TAU) free.push([cur, TAU]);
  // An arc running through 0 arrives as two pieces; join them.
  if (free.length > 1 && free[0][0] === 0 && free[free.length - 1][1] === TAU) {
    const tail = free.pop();
    free[0] = [tail[0], free[0][1] + TAU];
  }
  const total = free.reduce((sum, [a, b]) => sum + (b - a), 0);
  if (total < 1e-6) return Array.from({ length: n }, (_, i) => angleAt(i, n, startDeg));
  // Largest-remainder split of n across the arcs.
  const quotas = free.map(([a, b]) => (n * (b - a)) / total);
  const counts = quotas.map(Math.floor);
  const order = quotas.map((q, i) => [q - Math.floor(q), i]).sort((x, y) => y[0] - x[0]);
  // Count what is left once, up front: a bound recomputed per pass shrinks as
  // the counts grow and hands out too few places (peers ended up at NaN).
  const leftover = n - counts.reduce((sum, c) => sum + c, 0);
  for (let k = 0; k < leftover; k++) counts[order[k][1]]++;
  const out = [];
  free.forEach(([a, b], i) => {
    for (let j = 0; j < counts[i]; j++) out.push(a + ((b - a) * (j + 0.5)) / counts[i]);
  });
  const start = norm((startDeg * Math.PI) / 180);
  return out.sort((x, y) => norm(x - start) - norm(y - start));
}

/**
 * Where a peer icon's two label lines go: outward, away from the hub. A
 * label always written centred below its icon ran into the neighbour's and,
 * for anything below the hub, into the hub's own name. To the right of the
 * hub it starts right of the icon, to the left it ends left of it, and only
 * near the vertical axis is it centred above or below.
 */
export function radialPeerLabel(angle, iconR) {
  const ux = Math.cos(angle);
  const uy = Math.sin(angle);
  if (Math.abs(ux) <= 0.15) {
    return uy > 0
      ? { x: 0, anchor: "middle", nameY: iconR + 12, ipY: iconR + 24 }
      : { x: 0, anchor: "middle", nameY: -(iconR + 16), ipY: -(iconR + 4) };
  }
  const shift = uy * 8; // lean the block a little in the icon's own direction
  return { x: Math.sign(ux) * (iconR + 6), anchor: ux > 0 ? "start" : "end",
           nameY: -1 + shift, ipY: 11 + shift };
}

// ---- label geometry, shared by the dashboard topology and its test ---------------------------
// Rough text metrics of the diagram's labels (IBM Plex Mono at 10-11px).
const CHAR_W = 6.6;      // network label
const PEER_NAME_W = 6.0; // peer name   (same figures the bounding box uses)
const PEER_IP_W = 5.4;   // peer IP
const LINE_H = 11;

/** A rectangle {x0, y0, x1, y1}. */
const rect = (x0, y0, x1, y1) => ({ x0: Math.min(x0, x1), y0: Math.min(y0, y1), x1: Math.max(x0, x1), y1: Math.max(y0, y1) });

export function rectsOverlap(a, b) {
  return a.x0 < b.x1 && b.x0 < a.x1 && a.y0 < b.y1 && b.y0 < a.y1;
}

/**
 * Where a network box writes its label: the name one line under the box, and — for a partner
 * (an external network) — the word "Partner" on a second line. Centred on the box.
 */
export function networkLabelRect(cx, cy, name, partner, boxHalfH = 14) {
  const w = Math.max((name || "").length, partner ? 7 : 0) * CHAR_W;
  const top = cy + boxHalfH + 6;
  return rect(cx - w / 2, top, cx + w / 2, top + (partner ? 2 : 1) * LINE_H + 2);
}

/** The icon of a peer with its two label lines, as laid out by radialPeerLabel. */
export function peerLabelRect(px, py, label, name, ip, iconR = 11) {
  const w = Math.max((name || "").length * PEER_NAME_W, (ip || "").length * PEER_IP_W);
  const lx0 = label.anchor === "middle" ? px - w / 2 : label.anchor === "start" ? px + label.x : px + label.x - w;
  return rect(Math.min(px - iconR, lx0), py + Math.min(-iconR, label.nameY - 10),
              Math.max(px + iconR, lx0 + w), py + Math.max(iconR, label.ipY + 3));
}

/** How far, in radians, peers keep from a spoke to a first-ring network. */
export const SPOKE_CLEARANCE = 0.30;
/** A partner's label has a second line, so its spoke needs more room (see the test). */
export const PARTNER_SPOKE_CLEARANCE = 0.50;
