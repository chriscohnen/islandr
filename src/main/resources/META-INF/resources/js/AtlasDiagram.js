import { defineComponent } from "vue";
import { COOL_PALETTE } from "/js/Avatar.js";
import { t } from "/js/i18n.js";
import { aggregateEdges, EXPAND_SCALE, networkGrantShown } from "/js/AtlasEdges.js";
import { BUTTON_ZOOM_STEP, zoomKey } from "/js/diagramZoom.js";

// Layout constants (SVG viewBox units).
const W = 1000;
const H = 560;
const CIRCLE_GAP = 40;
const NODE_RADIUS = 16;
const NODE_RING_MARGIN = 26; // distance from circle edge to node centers
const MIN_CIRCLE_RADIUS = 90;
const HUB_SIZE = 20; // half-width of the hub's square icon
const HUB_MIN_DX = 130; // closest two hub squares may sit, so their names never collide
const HUB_GAP = 56; // vertical gap between the topmost circle's rim and the hub anchor

function curvePath(x1, y1, x2, y2, bow = 0.18) {
  const dx = x2 - x1, dy = y2 - y1;
  const dist = Math.hypot(dx, dy) || 1;
  const mx = (x1 + x2) / 2, my = (y1 + y2) / 2;
  const cx = mx + (-dy / dist) * dist * bow;
  const cy = my + (dx / dist) * dist * bow;
  return `M ${x1} ${y1} Q ${cx} ${cy} ${x2} ${y2}`;
}

// Point halfway along the quadratic curve curvePath() draws — where an
// aggregated edge puts its count.
function curveMid(x1, y1, x2, y2, bow = 0.18) {
  const dx = x2 - x1, dy = y2 - y1;
  const dist = Math.hypot(dx, dy) || 1;
  const cx = (x1 + x2) / 2 + (-dy / dist) * dist * bow;
  const cy = (y1 + y2) / 2 + (dx / dist) * dist * bow;
  return { x: 0.25 * x1 + 0.5 * cx + 0.25 * x2, y: 0.25 * y1 + 0.5 * cy + 0.25 * y2 };
}

// Vogel's sunflower model: distributes N points evenly across a disk's whole
// area (not just its rim), so a circle with many nodes actually uses its
// interior instead of leaving it empty.
const GOLDEN_ANGLE = Math.PI * (3 - Math.sqrt(5));

function sunflowerPoint(cx, cy, index, total, containerRadius) {
  const r = containerRadius * Math.sqrt((index + 0.5) / total);
  const theta = index * GOLDEN_ANGLE;
  return { x: cx + r * Math.cos(theta), y: cy + r * Math.sin(theta) };
}

// One circle's radius grows with its node count so packed nodes don't
// overlap — area-based (not circumference-based), since sunflower packing
// fills the interior. Adjacent points in the arrangement are ~1.2*R/sqrt(N)
// apart (empirical constant for the golden-angle spiral); solve for R that
// keeps that spacing above one node diameter plus a gap.
function circleRadiusFor(nodeCount) {
  if (nodeCount <= 1) return MIN_CIRCLE_RADIUS;
  const minSpacing = NODE_RADIUS * 2 + 10;
  const packedRadius = (minSpacing * Math.sqrt(nodeCount)) / 1.2;
  return Math.max(MIN_CIRCLE_RADIUS, packedRadius + NODE_RING_MARGIN);
}

// Relaxation packing: seed every circle along an outward spiral (so nothing
// starts stacked on top of anything else), then repeatedly (a) nudge every
// circle a little toward the group's centroid, keeping the cluster compact
// instead of drifting apart, (b) nudge same-groupKey circles toward each
// other's own sub-centroid, harder than the global pull, so sites sharing a
// gateway peer — physically the same location — end up next to each other
// instead of scattered wherever the spiral seed happened to drop them, and
// (c) push any pair that still overlaps apart along the line between their
// centers. A few dozen passes converge on a tight, roughly circular cluster
// that adapts naturally to wildly different radii (one huge site next to
// several small ones) — nothing here assumes a fixed row/column structure
// the way a shelf-pack layout would.
function relaxCirclePositions(items, iterations = 200) {
  if (items.length === 0) return items;
  const spiralStep = 2.4; // radians per item — golden-angle-ish spread, not a full turn each step
  items.forEach((item, i) => {
    const t = i * spiralStep;
    const spiralR = 6 * Math.sqrt(i);
    item.x = spiralR * Math.cos(t);
    item.y = spiralR * Math.sin(t);
  });

  const groups = new Map();
  for (const item of items) {
    if (!item.groupKey) continue;
    if (!groups.has(item.groupKey)) groups.set(item.groupKey, []);
    groups.get(item.groupKey).push(item);
  }
  const coLocatedGroups = Array.from(groups.values()).filter((g) => g.length > 1);

  for (let iter = 0; iter < iterations; iter++) {
    const cx = items.reduce((sum, i) => sum + i.x, 0) / items.length;
    const cy = items.reduce((sum, i) => sum + i.y, 0) / items.length;
    for (const item of items) {
      item.x += (cx - item.x) * 0.015;
      item.y += (cy - item.y) * 0.015;
    }

    for (const group of coLocatedGroups) {
      const gx = group.reduce((sum, i) => sum + i.x, 0) / group.length;
      const gy = group.reduce((sum, i) => sum + i.y, 0) / group.length;
      for (const item of group) {
        item.x += (gx - item.x) * 0.06;
        item.y += (gy - item.y) * 0.06;
      }
    }

    let anyOverlap = false;
    for (let i = 0; i < items.length; i++) {
      for (let j = i + 1; j < items.length; j++) {
        const a = items[i], b = items[j];
        const dx = b.x - a.x, dy = b.y - a.y;
        const dist = Math.hypot(dx, dy) || 0.01;
        const minDist = a.r + b.r + CIRCLE_GAP;
        if (dist < minDist) {
          anyOverlap = true;
          const push = (minDist - dist) / 2;
          const ux = dx / dist, uy = dy / dist;
          a.x -= ux * push; a.y -= uy * push;
          b.x += ux * push; b.y += uy * push;
        }
      }
    }
    if (!anyOverlap && iter > 10) break; // converged — stop early on easy layouts
  }
  return items;
}

const MIN_SCALE = 0.15;
const MAX_SCALE = 4;
const FIT_PADDING = 0.9;
// Screen-pixel movement below this, between pointerdown and pointerup on a
// user node, counts as a click (select/mode-switch) rather than a drag
// (grant creation) — see onWindowPointerUp.
const CLICK_DRAG_THRESHOLD = 6;

/**
 * One identity for one edge, used by the diagram and by the grants table in
 * AtlasView. It lived in both places with *different* formulas — the table
 * spelled out resourceId and siteId separately, the diagram collapsed them
 * into one slot — so the two never produced the same string for the same
 * edge. Nothing depended on them matching until now, which is exactly how
 * that kind of drift survives.
 *
 * The longer form wins: a network grant carries a siteId and no resourceId,
 * every other kind the reverse, and keeping both slots cannot collide.
 */
export function edgeKey(e) {
  return [e.subjectType, e.subjectId, e.resourceId, e.siteId, e.kind, e.roleId || ""].join("|");
}

export default defineComponent({
  name: "AtlasDiagram",
  props: {
    graph: { type: Object, required: true }, // { users, resources, edges, roles }
    tool: { type: String, default: "grant" }, // "grant" | "revoke"
    highlightedUserIds: { type: Array, default: () => [] }, // user ids for the active role filter
    selectedUserId: { type: String, default: null }, // focused user (direct-grant mode) — only their edges render
    selectedResourceId: { type: String, default: null }, // focused resource — only edges reaching it render
    selectedRoleId: { type: String, default: "" }, // role picked in the dropdown — its network grants render
    selectedSiteId: { type: String, default: null }, // focused site circle — only edges naming it (as subject or network-grant target) render
    selectedPeerId: { type: String, default: null }, // focused site-gateway peer (ADR-0025 diagnostics target) — ring only, no edge filtering
    // Edge under the pointer in the grants table below the diagram. Emphasises,
    // never filters: the selection props above remove edges from the picture,
    // which would be wrong here — the graph would rebuild on every mouse move
    // and drop the very edge the eye was following.
    rowHoverKey: { type: String, default: null },
    connectedUserIds: { type: Array, default: () => [] }, // users with a currently-connected client peer (ADR-0025) — also pingable
    // userId -> that user's currently-connected peers (id/name/assignedIp), same
    // shape AtlasView already builds for the diagnostics buttons — reused here so
    // the user-node hover can list each connected device's IP, not just "online".
    connectedPeersByUserId: { type: Object, default: () => ({}) },
    // Site-gateway peers currently online (ADR-0025's diagnostics target,
    // same "last handshake in the live window" source as connectedUserIds —
    // /api/v1/peers/live, just the type="site" entries instead of client
    // ones). Drives the gateway diamond's own hover card and online dot,
    // the same way connectedUserIds/connectedPeersByUserId drive a user's.
    connectedGatewayPeerIds: { type: Array, default: () => [] },
    // peerId -> { name, assignedIp, lastHandshake } for those same live
    // site-gateway peers, for the hover card's IP row.
    gatewayPeerLiveById: { type: Object, default: () => ({}) },
    // The Hub's own tunnel address(es) (network+1 of wgSubnet/wgSubnet6), for the
    // Hub node's hover card. hubIp6 is null on IPv4-only installs.
    hubIp4: { type: String, default: null },
    hubIp6: { type: String, default: null },
    activeTypes: { type: Array, default: () => [] }, // non-empty = show only resources of these types
    activeUserIds: { type: Array, default: () => [] }, // non-empty = show only these users
    // ADR-0025: while a diagnostics probe is open, the probed hub -> [site-gateway] ->
    // target chain (same shape as the backend's PathHop list) is drawn as an overlay
    // on top of the existing grant graph. probeLabel is the short text shown at the
    // last segment's midpoint (e.g. "37.5 ms" or "✕ 100%"); null path = no overlay.
    probePath: { type: Array, default: null },
    probeLabel: { type: String, default: "" },
    probeReachable: { type: Boolean, default: true },
    // True while probePath is the client-synthesized route and no ping
    // result has landed yet (AtlasView's probePending) — draws the overlay
    // dashed/neutral instead of solid green, so it reads as "testing…" not
    // as an outcome nobody has measured yet.
    probePending: { type: Boolean, default: false },
  },
  emits: ["drag-grant", "drag-grant-network", "revoke-edge", "edge-click", "user-click", "resource-click", "peer-click", "site-click"],
  data() {
    return {
      dragFromUserId: null,
      dragFromIsGateway: false, // true when dragFromUserId is a site's gateway node, not a user
      dragFromGatewayPeerId: null, // the gateway node's underlying Peer id, if the site has one
      dragFromGatewayPeerName: null,
      dragFromGatewaySiteName: null,
      dragFromResourceId: null, // set instead of dragFromUserId when the drag starts on a resource node
      dragPointer: null, // { x, y } in content coords, while dragging
      dragStartClient: null, // { x, y } in raw client px, to distinguish a click from a drag
      dragMoved: false,
      view: { scale: 1, tx: 0, ty: 0 },
      panning: false,
      panStart: null,
      hoveredNode: null, // node under the pointer, for the hover tooltip
      hoveredKind: null, // "resource" | "user" | "hub" — which card layout to render
      hoverPos: { x: 0, y: 0 }, // tooltip position, in container px
      hoveredEdgeKey: null, // edge under the pointer
      // { type: "user"|"resource"|"circle", id } — whichever clickable
      // element the pointer plainly hovers (no drag in progress). Merged
      // with dragHoverTarget by visualHoverTarget() so hovering a
      // selectable element gets the exact same "activated" ring/fill the
      // drag-to-grant interaction already shows for its drop targets.
      hoverActivated: null,
    };
  },
  computed: {
    highlightedUserIdSet() {
      return new Set(this.highlightedUserIds);
    },
    connectedUserIdSet() {
      return new Set(this.connectedUserIds);
    },
    connectedGatewayPeerIdSet() {
      return new Set(this.connectedGatewayPeerIds);
    },
    // Inclusive filter (empty = show everything), same as the topology
    // map's type chips. Filtered-out nodes are dropped entirely, not just
    // dimmed — their edges disappear for free, since edgeLines below only
    // draws edges between nodes that made it into nodesById.
    visibleResources() {
      if (this.activeTypes.length === 0) return this.graph.resources;
      const active = new Set(this.activeTypes);
      return this.graph.resources.filter((r) => active.has(r.type));
    },
    visibleUsers() {
      if (this.activeUserIds.length === 0) return this.graph.users;
      const active = new Set(this.activeUserIds);
      return this.graph.users.filter((u) => active.has(u.id));
    },
    // One entry per site + one synthetic "mobile" entry for every User.
    circles() {
      const bySite = new Map();
      for (const r of this.visibleResources) {
        if (!bySite.has(r.siteId)) {
          bySite.set(r.siteId, {
            id: r.siteId, name: r.siteName, cidr: r.siteCidr,
            gatewayPeerId: r.siteGatewayPeerId, gatewayPeerName: r.siteGatewayPeerName, resources: [],
          });
        }
        bySite.get(r.siteId).resources.push(r);
      }
      // A site that only ever grants (site-direct) or only ever receives a
      // network grant has no ResourceNode of its own — without this, its
      // gateway node (site-direct) or the network-grant edge's target
      // (network-grant) would have no circle to attach to.
      const grantingSiteIds = new Set(
          this.graph.edges.filter((e) => e.subjectType === "site").map((e) => e.subjectId));
      const networkGrantedSiteIds = new Set(
          this.graph.edges.filter((e) => e.kind === "network-grant" && e.siteId).map((e) => e.siteId));
      for (const site of (this.graph.sites || [])) {
        if (!bySite.has(site.id) && (grantingSiteIds.has(site.id) || networkGrantedSiteIds.has(site.id))) {
          bySite.set(site.id, {
            id: site.id, name: site.name, cidr: site.cidr,
            gatewayPeerId: site.gatewayPeerId, gatewayPeerName: site.gatewayPeerName, resources: [],
          });
        }
      }
      const out = [];
      if (this.visibleUsers.length > 0) {
        out.push({ id: "__mobile__", name: t("atlas.circle_mobile"), kind: "mobile", nodes: this.visibleUsers });
      }
      // site-multi-cidr: a partner with several address ranges shows the first and "+n"
      const extraRanges = new Map((this.graph.sites || []).map((s) => [s.id, Math.max(0, (s.cidrs || []).length - 1)]));
      const allRanges = new Map((this.graph.sites || []).map((s) => [s.id, (s.cidrs || []).join(", ")]));
      for (const site of bySite.values()) {
        out.push({
          id: site.id, name: site.name, cidr: site.cidr,
          cidrExtra: extraRanges.get(site.id) || 0, cidrAll: allRanges.get(site.id) || site.cidr,
          gatewayPeerId: site.gatewayPeerId, gatewayPeerName: site.gatewayPeerName,
          kind: "site", nodes: site.resources,
        });
      }
      return out;
    },
    layout() {
      const circles = this.circles;
      const mobileEntry = circles.find((c) => c.kind === "mobile");
      const siteEntries = circles.filter((c) => c.kind !== "mobile");

      // Site circles are packed via relaxation (spiral seed + iterative
      // overlap resolution) into a compact cluster, rather than lined up in
      // a strip or forced into rows. Sites sharing a gateway peer are the
      // same physical location, so they're tagged with a shared groupKey —
      // the relaxation pulls them toward each other extra hard.
      const siteItems = siteEntries.map((c) => ({
        ref: c, r: circleRadiusFor(c.nodes.length), groupKey: c.gatewayPeerId || null,
      }));
      siteItems.sort((a, b) => b.r - a.r);
      relaxCirclePositions(siteItems);

      let mobileItem = null;
      if (mobileEntry) {
        const mobileR = circleRadiusFor(mobileEntry.nodes.length);
        if (siteItems.length > 0) {
          // Mobile/roaming sits centered below the packed site blob, since
          // it represents people rather than a physical network — visually
          // distinct from the site circles clustered above it.
          const minX = Math.min(...siteItems.map((c) => c.x - c.r));
          const maxX = Math.max(...siteItems.map((c) => c.x + c.r));
          const maxY = Math.max(...siteItems.map((c) => c.y + c.r));
          mobileItem = { ref: mobileEntry, r: mobileR, x: (minX + maxX) / 2, y: maxY + CIRCLE_GAP + mobileR };
        } else {
          mobileItem = { ref: mobileEntry, r: mobileR, x: 0, y: 0 };
        }
      }

      const allItems = mobileItem ? [...siteItems, mobileItem] : siteItems;

      // The greedy packer clusters circles into a roughly round blob, but
      // the canvas is wide (viewBox is ~1.8:1) — fitToContent scales
      // uniformly to the tighter dimension, so a round blob leaves large
      // empty margins left/right. Stretch positions (not radii) horizontally
      // around the blob's center so the packed shape's aspect ratio
      // approaches the canvas's, without introducing overlaps.
      if (allItems.length > 1) {
        const minX = Math.min(...allItems.map((c) => c.x - c.r));
        const maxX = Math.max(...allItems.map((c) => c.x + c.r));
        const minY = Math.min(...allItems.map((c) => c.y - c.r));
        const maxY = Math.max(...allItems.map((c) => c.y + c.r));
        const blobW = maxX - minX, blobH = maxY - minY;
        const targetAspect = W / H;
        if (blobH > 0 && blobW / blobH < targetAspect) {
          const stretch = Math.min(2.2, targetAspect / (blobW / blobH));
          const cx0 = (minX + maxX) / 2;
          for (const item of allItems) item.x = cx0 + (item.x - cx0) * stretch;
        }
      }

      return allItems.map((item) => {
        const c = item.ref;
        const color = COOL_PALETTE[circles.indexOf(c) % COOL_PALETTE.length];
        const nodes = c.nodes.map((n, ni) => {
          const pos = c.nodes.length <= 1
              ? { x: item.x, y: item.y }
              : sunflowerPoint(item.x, item.y, ni, c.nodes.length, item.r - NODE_RING_MARGIN);
          return { ...n, x: pos.x, y: pos.y, circleId: c.id, isUser: c.kind === "mobile" };
        });
        // One gateway (grant-subject) node per site circle, sitting exactly
        // on the circle's rim (2026-08-22 feedback: previously floated just
        // inside it, reading as "part of the network" rather than "the door
        // into it") — anchored on the right side (3 o'clock), not the top,
        // so it never collides with the external name/CIDR label above.
        // When the site actually has a gateway peer, the diamond doubles as
        // that peer's own diagnostics target (ADR-0025) — pingable directly,
        // distinct from pinging a resource behind it.
        if (c.kind === "site") {
          nodes.push({
            id: c.id, name: c.name, kind: "gateway",
            x: item.x + item.r, y: item.y,
            circleId: c.id, isUser: false, isGateway: true,
            peerId: c.gatewayPeerId || null, peerName: c.gatewayPeerName || null,
            cidr: c.cidr || null,
          });
        }
        return { ...c, cx: item.x, cy: item.y, r: item.r, color, nodes };
      });
    },
    nodesById() {
      const m = new Map();
      for (const circle of this.layout) for (const n of circle.nodes) m.set(n.id, n);
      return m;
    },
    circlesById() {
      const m = new Map();
      for (const circle of this.layout) m.set(circle.id, circle);
      return m;
    },
    edgeLines() {
      // A focused user or resource (click-select) shows only edges touching
      // that one node — every other edge is hidden entirely, not just
      // dimmed, so the graph reads as "what can this reach / be reached by"
      // without noise. The two focuses are mutually exclusive (see
      // AtlasView's click handlers). Site focus/filtering is out of scope
      // for v1 (sites are grant subjects, not a filter mode), so only user
      // focus needs a subjectType check here.
      let source = this.graph.edges;
      if (this.selectedUserId) source = source.filter((e) => e.subjectType === "user" && e.subjectId === this.selectedUserId);
      else if (this.selectedResourceId) source = source.filter((e) => e.resourceId === this.selectedResourceId);
      // A focused site shows only grants that name it directly: site-direct
      // grants where it's the granting subject, and network-grant edges
      // that target it — the two ways a site itself (not one of its
      // resources) participates in the grant graph.
      else if (this.selectedSiteId) {
        source = source.filter((e) =>
            (e.subjectType === "site" && e.subjectId === this.selectedSiteId) ||
            (e.kind === "network-grant" && e.siteId === this.selectedSiteId));
      }
      // Network-grant edges are a deliberate exception to the "unfiltered
      // default view shows everything" rule every other edge kind follows:
      // confirmed with the user, a network grant's circle highlight/arrow
      // must never appear unless the granted user is actually selected, or
      // the granted site itself is selected — not in the default view, and
      // not while a resource is focused instead (a network grant isn't
      // resource-focused at all).
      // The hovered table row is the third way in, and it belongs here for
      // the same reason the other two do: the rule keeps the default view
      // quiet, it does not hide network grants from someone pointing at one.
      // A hover names exactly one grant, lasts as long as the pointer does,
      // and without this the row would dim every other edge and light
      // nothing — the one outcome worse than not reacting at all.
      // A role picked in the dropdown is a fourth way in: its network grants are what that
      // role gets, so they are drawn (networkGrantShown).
      source = source.filter((e) => networkGrantShown(e, {
        selectedUserId: this.selectedUserId, selectedSiteId: this.selectedSiteId,
        selectedRoleId: this.selectedRoleId, hovered: !!this.rowHoverKey && edgeKey(e) === this.rowHoverKey }));
      return source
          .filter((e) => {
            if (!this.nodesById.has(e.subjectId)) return false;
            // A network-grant edge targets a circle (via siteId), every
            // other kind targets a resource node (via resourceId).
            return e.kind === "network-grant" ? this.circlesById.has(e.siteId) : this.nodesById.has(e.resourceId);
          })
          .map((e) => {
            const from = this.nodesById.get(e.subjectId);
            let toX, toY;
            if (e.kind === "network-grant") {
              // Land the arrowhead on the circle's own rim (nearest point to
              // the source), not floating over whatever node sits inside it
              // — the target is the whole network, not a specific resource.
              const circle = this.circlesById.get(e.siteId);
              const dx = circle.cx - from.x, dy = circle.cy - from.y;
              const dist = Math.hypot(dx, dy) || 1;
              toX = circle.cx - (dx / dist) * circle.r;
              toY = circle.cy - (dy / dist) * circle.r;
            } else {
              const to = this.nodesById.get(e.resourceId);
              toX = to.x; toY = to.y;
            }
            return {
              edge: e,
              path: curvePath(from.x, from.y, toX, toY),
              key: edgeKey(e),
            };
          });
    },
    // Whether grant edges are folded into one counted line per subject, site
    // and kind (AtlasEdges.js). Off as soon as the viewer asks about something
    // specific — a selection, a hovered table row, the revoke tool (which needs
    // every individual edge to click) — or has zoomed in far enough to read
    // single lines.
    edgesAggregated() {
      return !this.selectedUserId && !this.selectedResourceId && !this.selectedSiteId
          && !this.rowHoverKey && this.tool !== "revoke" && this.view.scale < EXPAND_SCALE;
    },
    // edgeLines split into what is drawn one by one and what is drawn as a
    // counted group. The hovered user or resource keeps its individual lines.
    edgeSplit() {
      if (!this.edgesAggregated) return { lines: this.edgeLines, groupLines: [] };
      const h = this.hoverActivated;
      const circleOf = (id) => this.nodesById.get(id)?.circleId;
      const { singles, groups } = aggregateEdges(this.edgeLines.map((l) => l.edge), {
        circleOfSubject: circleOf,
        circleOfResource: circleOf,
        expand: (e) => !!h && ((h.type === "user" && e.subjectId === h.id) || (h.type === "resource" && e.resourceId === h.id)),
      });
      const single = new Set(singles);
      const slot = new Map(); // per subject+circle: kinds fan out so two lines do not lie on each other
      const groupLines = groups.map((g) => {
        const from = this.nodesById.get(g.subjectId);
        const circle = this.circlesById.get(g.circleId);
        const pair = g.subjectId + "|" + g.circleId;
        const i = slot.get(pair) || 0;
        slot.set(pair, i + 1);
        const bow = 0.18 + 0.1 * i;
        const dx = circle.cx - from.x, dy = circle.cy - from.y;
        const dist = Math.hypot(dx, dy) || 1;
        const toX = circle.cx - (dx / dist) * circle.r;
        const toY = circle.cy - (dy / dist) * circle.r;
        const mid = curveMid(from.x, from.y, toX, toY, bow);
        return {
          key: g.key, kind: g.kind, count: g.count,
          path: curvePath(from.x, from.y, toX, toY, bow),
          lx: mid.x, ly: mid.y,
          width: 1.5 + Math.min(g.count, 12) * 0.12,
        };
      });
      return { lines: this.edgeLines.filter((l) => single.has(l.edge)), groupLines };
    },
    // Sites targeted by a currently-visible network-grant edge (i.e. still
    // present in edgeLines after the selectedUserId/selectedResourceId
    // filter above) — drives the circle's highlight stroke. Confirmed with
    // the user: this must only show when the relevant user is selected, not
    // unconditionally for every network grant system-wide.
    networkGrantedCircleIds() {
      return new Set(
          this.edgeLines.filter((l) => l.edge.kind === "network-grant").map((l) => l.edge.siteId));
    },
    // While actively dragging a grant line, whichever valid drop target the
    // pointer currently sits over — resolved by geometry against the live
    // dragPointer, not by DOM hit-testing (that only runs once, on drop).
    // Drives the "this is what will be granted if you let go now" feedback:
    // a resource node when dragging from a user/gateway, or the whole site
    // circle when dragging a resource onto a site's gateway diamond (a
    // site-direct grant is conceptually "the network", not the diamond icon
    // itself).
    dragHoverTarget() {
      if (!this.dragMoved || this.tool !== "grant" || !this.dragPointer) return null;
      if (this.dragFromUserId) {
        for (const circle of this.layout) {
          for (const node of circle.nodes) {
            if (node.isUser || node.isGateway) continue;
            if (Math.hypot(node.x - this.dragPointer.x, node.y - this.dragPointer.y) <= NODE_RADIUS) {
              return { type: "resource", id: node.id };
            }
          }
        }
        // Over no resource, but on a network or its gateway: that drop grants the whole network.
        if (!this.dragFromIsGateway) {
          const c = this.networkDropAt(this.dragPointer);
          if (c) return { type: "circle", id: c.id };
        }
        return null;
      }
      if (this.dragFromResourceId) {
        for (const circle of this.layout) {
          const gw = circle.nodes.find((n) => n.isGateway);
          if (!gw) continue;
          if (Math.hypot(gw.x - this.dragPointer.x, gw.y - this.dragPointer.y) <= NODE_RADIUS) {
            return { type: "circle", id: circle.id };
          }
        }
        return null;
      }
      return null;
    },
    // What the "activated" ring/fill treatment should point at right now:
    // the live drag drop-target while a grant-line drag is in progress, else
    // whichever selectable element (user, resource, site circle) the pointer
    // plainly hovers. Same shape as dragHoverTarget ({ type, id }) so every
    // render site that used to check dragHoverTarget can check this instead.
    visualHoverTarget() {
      if (this.dragMoved && this.tool === "grant" && this.dragPointer) return this.dragHoverTarget;
      return this.hoverActivated;
    },
    // A single fixed anchor for the Hub (2026-08-22 feedback: previously
    // absent from the graph entirely, even though it's the actual origin of
    // every probe drawn here). Centered above the packed site cluster —
    // mirrors how the "mobile" circle sits centered below it — computed from
    // the already-laid-out circles rather than folded into the relaxation
    // pass, since it's a single point, not something that needs packing.
    // Networks that are a partner's, reached through the hub's own address.
    externalSiteIds() {
      return new Set((this.graph.sites || []).filter((s) => s.kind === "external").map((s) => s.id));
    },
    hubPoint() {
      return this.hubNodes.find((h) => h.central);
    },
    // atlas-edge-hubs: one square per hub in a single row above the cluster —
    // the central hub plus every edge hub that serves a network. Each sits
    // over the networks it serves, spread apart so neighbours never overlap.
    // With no edge hubs this is the one central square it always was.
    hubNodes() {
      const circles = this.layout;
      const edgeHubs = this.graph.edgeHubs || [];
      if (circles.length === 0) {
        return [{ id: "__hub__", central: true, name: t("atlas.diagnostics_hop_hub"), x: W / 2, y: H / 2 - 140, circles: [] }];
      }
      const siteHub = new Map((this.graph.sites || []).map((s) => [s.id, s.edgeHubId || null]));
      const topY = Math.min(...circles.map((c) => c.cy - c.r));
      const y = topY - HUB_GAP - HUB_SIZE;
      const avg = (list) => list.reduce((sum, c) => sum + c.cx, 0) / list.length;
      const nodes = [];
      const edgeServed = new Set();
      for (const h of edgeHubs) {
        const served = circles.filter((c) => siteHub.get(c.id) === h.id);
        served.forEach((c) => edgeServed.add(c.id));
        // A hub with no visible network still gets its square (at the right
        // edge); dropping it would look like the hub is gone.
        const x = served.length ? avg(served) : Math.max(...circles.map((c) => c.cx));
        nodes.push({ id: h.id, central: false, name: h.name, x, y, circles: served });
      }
      // The central hub also keeps the roaming users' circle, which no edge serves.
      const central = circles.filter((c) => !edgeServed.has(c.id));
      nodes.push({ id: "__hub__", central: true, name: t("atlas.diagnostics_hop_hub"),
        x: central.length ? avg(central) : avg(circles), y, circles: nodes.length > 1 || edgeServed.size ? central : [] });
      nodes.sort((a, b) => a.x - b.x);
      for (let i = 1; i < nodes.length; i++) {
        nodes[i].x = Math.max(nodes[i].x, nodes[i - 1].x + HUB_MIN_DX);
      }
      return nodes;
    },
    // Maps a PathHop list (ADR-0025's hub -> [site-gateway] -> resource/peer
    // chain, as returned by the ping/tracepath endpoints) onto actual
    // on-screen points, so the probed connection can be drawn as an overlay
    // on top of the existing grant graph rather than only described in the
    // dialog's text. A hop that can't be resolved to a node on the current
    // graph (e.g. filtered out) just breaks the overlay off early rather
    // than drawing a line to nowhere.
    probeOverlay() {
      if (!this.probePath || this.probePath.length < 2) return null;
      const points = [];
      for (const hop of this.probePath) {
        let pt = null;
        if (hop.kind === "hub") {
          pt = this.hubPoint;
        } else if (hop.kind === "site-gateway" || hop.kind === "peer") {
          const circle = this.layout.find((c) => c.gatewayPeerId === hop.id);
          const gwNode = circle && circle.nodes.find((n) => n.isGateway);
          if (gwNode) pt = { x: gwNode.x, y: gwNode.y };
        } else if (hop.kind === "resource") {
          const n = this.nodesById.get(hop.id);
          if (n) pt = { x: n.x, y: n.y };
        }
        if (!pt) break;
        points.push(pt);
      }
      if (points.length < 2) return null;
      let d = "M " + points[0].x + " " + points[0].y;
      for (let i = 1; i < points.length; i++) d += " L " + points[i].x + " " + points[i].y;
      const last = points[points.length - 1];
      const prev = points[points.length - 2];
      return { path: d, labelX: (last.x + prev.x) / 2, labelY: (last.y + prev.y) / 2 - 10 };
    },
    contentBounds() {
      if (this.layout.length === 0) return { minX: 0, minY: 0, maxX: W, maxY: H };
      let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
      for (const circle of this.layout) {
        minX = Math.min(minX, circle.cx - circle.r);
        maxX = Math.max(maxX, circle.cx + circle.r);
        minY = Math.min(minY, circle.cy - circle.r - 24);
        maxY = Math.max(maxY, circle.cy + circle.r);
      }
      for (const hub of this.hubNodes) {
        minY = Math.min(minY, hub.y - HUB_SIZE - 20);
        minX = Math.min(minX, hub.x - HUB_SIZE - 10);
        maxX = Math.max(maxX, hub.x + HUB_SIZE + 10);
      }
      return { minX, minY, maxX, maxY };
    },
    contentTransform() {
      return "translate(" + this.view.tx + "," + this.view.ty + ") scale(" + this.view.scale + ")";
    },
    canZoomIn() { return this.view.scale < MAX_SCALE - 1e-6; },
    canZoomOut() { return this.view.scale > MIN_SCALE + 1e-6; },
  },
  watch: {
    graph() {
      this.$nextTick(() => this.fitToContent());
    },
  },
  mounted() {
    this.fitToContent();
    window.addEventListener("keydown", this.onKeyDown);
  },
  beforeUnmount() {
    window.removeEventListener("keydown", this.onKeyDown);
  },
  methods: {
    // Dashed hub -> network line that keeps clear of every other network's
    // circle: straight when nothing is in the way, otherwise a curve bent to
    // whichever side first clears them all (straight again if none does).
    hubLinkPath(hub, c) {
      const x1 = hub.x, y1 = hub.y + HUB_SIZE, x2 = c.cx, y2 = c.cy - c.r;
      const straight = "M" + x1 + "," + y1 + " L" + x2 + "," + y2;
      const others = this.layout.filter((o) => o.id !== c.id);
      const clear = (pointAt) => {
        for (let i = 1; i < 24; i++) {
          const p = pointAt(i / 24);
          if (others.some((o) => Math.hypot(p.x - o.cx, p.y - o.cy) < o.r + 6)) return false;
        }
        return true;
      };
      if (clear((t) => ({ x: x1 + (x2 - x1) * t, y: y1 + (y2 - y1) * t }))) return straight;
      const dx = x2 - x1, dy = y2 - y1, len = Math.hypot(dx, dy) || 1;
      const nx = -dy / len, ny = dx / len; // unit normal
      const mx = (x1 + x2) / 2, my = (y1 + y2) / 2;
      for (const d of [60, -60, 120, -120, 180, -180, 260, -260]) {
        const cx = mx + nx * d, cy = my + ny * d;
        const at = (t) => ({
          x: (1 - t) * (1 - t) * x1 + 2 * (1 - t) * t * cx + t * t * x2,
          y: (1 - t) * (1 - t) * y1 + 2 * (1 - t) * t * cy + t * t * y2,
        });
        if (clear(at)) return "M" + x1 + "," + y1 + " Q" + cx + "," + cy + " " + x2 + "," + y2;
      }
      return straight;
    },
    t(key, vars) { return t(key, vars); },
    svgPoint(evt) {
      const svg = this.$refs.svg;
      const pt = svg.createSVGPoint();
      pt.x = evt.clientX;
      pt.y = evt.clientY;
      const ctm = svg.getScreenCTM();
      const local = pt.matrixTransform(ctm.inverse());
      return { x: local.x, y: local.y };
    },
    screenToContent(evt) {
      const p = this.svgPoint(evt);
      return { x: (p.x - this.view.tx) / this.view.scale, y: (p.y - this.view.ty) / this.view.scale };
    },
    clientDeltaToViewBox(dxClient, dyClient) {
      const rect = this.$refs.svg.getBoundingClientRect();
      return { dx: dxClient * (W / rect.width), dy: dyClient * (H / rect.height) };
    },
    fitToContent() {
      const b = this.contentBounds;
      const contentW = Math.max(1, b.maxX - b.minX);
      const contentH = Math.max(1, b.maxY - b.minY);
      const scale = Math.min(MAX_SCALE, Math.max(MIN_SCALE,
          Math.min(W / contentW, H / contentH) * FIT_PADDING));
      const cx = (b.minX + b.maxX) / 2;
      const cy = (b.minY + b.maxY) / 2;
      this.view = { scale, tx: W / 2 - cx * scale, ty: H / 2 - cy * scale };
    },
    onBackgroundPointerDown(evt) {
      this.panning = true;
      this.panStart = { clientX: evt.clientX, clientY: evt.clientY, tx: this.view.tx, ty: this.view.ty };
      window.addEventListener("pointermove", this.onBackgroundPointerMove);
      window.addEventListener("pointerup", this.onBackgroundPointerUp, { once: true });
    },
    onBackgroundPointerMove(evt) {
      if (!this.panning || !this.panStart) return;
      const { dx, dy } = this.clientDeltaToViewBox(
          evt.clientX - this.panStart.clientX, evt.clientY - this.panStart.clientY);
      this.view = { ...this.view, tx: this.panStart.tx + dx, ty: this.panStart.ty + dy };
    },
    onBackgroundPointerUp() {
      this.panning = false;
      this.panStart = null;
      window.removeEventListener("pointermove", this.onBackgroundPointerMove);
    },
    // Wheel-zoom was removed (2026-08-11 feedback: too fast/twitchy on a
    // trackpad) in favor of the +/- buttons and keyboard shortcuts below,
    // both anchored on the viewBox center rather than the cursor.
    zoomAt(cursorX, cursorY, factor) {
      const contentX = (cursorX - this.view.tx) / this.view.scale;
      const contentY = (cursorY - this.view.ty) / this.view.scale;
      const scale = Math.min(MAX_SCALE, Math.max(MIN_SCALE, this.view.scale * factor));
      this.view = { scale, tx: cursorX - contentX * scale, ty: cursorY - contentY * scale };
    },
    onKeyDown(evt) {
      const k = zoomKey(evt);
      if (!k) return;
      evt.preventDefault();
      if (k === "in") this.zoomInBtn();
      else if (k === "out") this.zoomOutBtn();
      else this.fitToContent();
    },
    zoomInBtn() { this.zoomAt(W / 2, H / 2, BUTTON_ZOOM_STEP); },
    zoomOutBtn() { this.zoomAt(W / 2, H / 2, 1 / BUTTON_ZOOM_STEP); },
    onNodePointerDown(node, evt) {
      // Every user, gateway (site), or resource node tracks pointer movement,
      // regardless of tool — a click (no movement) always means
      // select/mode-switch (emitted on pointerup below, user/resource nodes
      // only — see onWindowPointerUp); only a real drag additionally
      // requires tool==="grant" to attempt a grant. A resource-started drag
      // is the mirror of the user/gateway-started one: same grant dialog and
      // API call, just reached by grabbing the resource end of the line
      // instead of the site's gateway diamond.
      evt.preventDefault();
      if (node.isUser || node.isGateway) {
        this.dragFromUserId = node.id;
        this.dragFromIsGateway = !!node.isGateway;
        this.dragFromGatewayPeerId = node.isGateway ? node.peerId : null;
        this.dragFromGatewayPeerName = node.isGateway ? node.peerName : null;
        this.dragFromGatewaySiteName = node.isGateway ? node.name : null;
        this.dragFromResourceId = null;
      } else {
        this.dragFromResourceId = node.id;
        this.dragFromUserId = null;
        this.dragFromIsGateway = false;
      }
      this.dragStartClient = { x: evt.clientX, y: evt.clientY };
      this.dragMoved = false;
      this.dragPointer = this.screenToContent(evt);
      window.addEventListener("pointermove", this.onWindowPointerMove);
      window.addEventListener("pointerup", this.onWindowPointerUp, { once: true });
      window.addEventListener("pointercancel", this.onWindowPointerCancel, { once: true });
    },
    onWindowPointerMove(evt) {
      if (!this.dragMoved && this.dragStartClient) {
        const dx = evt.clientX - this.dragStartClient.x;
        const dy = evt.clientY - this.dragStartClient.y;
        if (Math.hypot(dx, dy) > CLICK_DRAG_THRESHOLD) this.dragMoved = true;
      }
      this.dragPointer = this.screenToContent(evt);
    },
    endDrag() {
      window.removeEventListener("pointermove", this.onWindowPointerMove);
      window.removeEventListener("pointerup", this.onWindowPointerUp);
      window.removeEventListener("pointercancel", this.onWindowPointerCancel);
      this.dragFromUserId = null;
      this.dragFromIsGateway = false;
      this.dragFromGatewayPeerId = null;
      this.dragFromGatewayPeerName = null;
      this.dragFromGatewaySiteName = null;
      this.dragFromResourceId = null;
      this.dragPointer = null;
      this.dragStartClient = null;
      this.dragMoved = false;
    },
    onWindowPointerUp(evt) {
      const fromUserId = this.dragFromUserId;
      const fromIsGateway = this.dragFromIsGateway;
      const fromGatewayPeerId = this.dragFromGatewayPeerId;
      const fromGatewayPeerName = this.dragFromGatewayPeerName;
      const fromGatewaySiteName = this.dragFromGatewaySiteName;
      const fromResourceId = this.dragFromResourceId;
      const moved = this.dragMoved;
      let resourceId = null;
      let gatewaySubjectId = null;
      let networkId = null;
      if (moved && this.tool === "grant") {
        const target = document.elementFromPoint(evt.clientX, evt.clientY);
        if (fromUserId) {
          resourceId = target && target.closest("[data-resource-id]")
              ? target.closest("[data-resource-id]").getAttribute("data-resource-id")
              : null;
          if (!resourceId && !fromIsGateway) {
            const c = this.networkDropAt(this.screenToContent(evt));
            networkId = c ? c.id : null;
          }
        } else if (fromResourceId) {
          // Mirror of the above: dropped on a gateway diamond instead of a
          // resource circle. Only gateway (site) nodes are valid drop
          // targets for a resource-started drag — dropping on a user node
          // is a no-op, since a resource dragging onto a person would need
          // the same role-vs-direct disambiguation the user-started drag
          // gets from the toolbar's role picker, which a resource-started
          // drag has no equivalent context for.
          const gatewayEl = target && target.closest('[data-subject-kind="gateway"]');
          gatewaySubjectId = gatewayEl ? gatewayEl.getAttribute("data-subject-id") : null;
        }
      }
      this.endDrag();
      if (moved) {
        if (resourceId && fromUserId) {
          this.$emit("drag-grant", { subjectType: fromIsGateway ? "site" : "user", subjectId: fromUserId, resourceId });
        } else if (networkId && fromUserId) {
          this.$emit("drag-grant-network", { subjectId: fromUserId, siteId: networkId });
        } else if (gatewaySubjectId && fromResourceId) {
          this.$emit("drag-grant", { subjectType: "site", subjectId: gatewaySubjectId, resourceId: fromResourceId });
        }
      } else if (fromUserId && !fromIsGateway) {
        this.$emit("user-click", fromUserId);
      } else if (fromUserId && fromIsGateway && fromGatewayPeerId) {
        // A plain click on a gateway node that actually has a peer behind it
        // (ADR-0025) — a hub-local site's diamond (no gateway peer) stays a
        // no-op, since there's nothing to ping at that hop.
        this.$emit("peer-click", { peerId: fromGatewayPeerId, peerName: fromGatewayPeerName, siteName: fromGatewaySiteName });
      }
    },
    // The network under a content-space point, the smallest when circles overlap.
    circleAt(pt) {
      let best = null;
      for (const c of this.layout) {
        if (Math.hypot(c.cx - pt.x, c.cy - pt.y) <= c.r && (!best || c.r < best.r)) best = c;
      }
      return best;
    },
    // Where a user drop means "the whole network": the network's gateway
    // diamond, which sits on the circle's rim and so often outside it, or
    // anywhere inside the circle.
    networkDropAt(pt) {
      for (const c of this.layout) {
        const gw = c.nodes.find((n) => n.isGateway);
        if (gw && Math.hypot(gw.x - pt.x, gw.y - pt.y) <= NODE_RADIUS) return c;
      }
      return this.circleAt(pt);
    },
    onWindowPointerCancel() {
      this.endDrag();
    },
    onEdgeClick(edge) {
      if (this.tool === "revoke") { this.$emit("revoke-edge", edge); return; }
      this.$emit("edge-click", edge);
    },
    onEdgeHover(key) {
      this.hoveredEdgeKey = key;
    },
    onEdgeLeave() {
      this.hoveredEdgeKey = null;
    },
    // Dim/highlight precedence: a focused user (click-select) always wins
    // over the role-membership highlight, since focusing narrows attention
    // to one specific person regardless of which role is active. Resource
    // focus follows the same idea on the resource side — user and resource
    // focus are mutually exclusive (AtlasView clears one when the other is set).
    // Gateway (site) nodes have their own, separate focus (selectedPeerId,
    // ADR-0025) — it never dims/hides anything else, since picking a peer to
    // ping is not a grant-graph filter the way user/resource focus is.
    nodeDimmed(node) {
      if (node.isGateway) return false;
      if (node.isUser) {
        if (this.selectedUserId) return node.id !== this.selectedUserId;
        if (this.highlightedUserIds.length > 0) return !this.highlightedUserIdSet.has(node.id);
        return false;
      }
      return this.selectedResourceId ? node.id !== this.selectedResourceId : false;
    },
    nodeHighlighted(node) {
      if (node.isGateway) return !!(this.selectedPeerId && node.peerId === this.selectedPeerId);
      if (node.isUser) {
        if (this.selectedUserId) return node.id === this.selectedUserId;
        return this.highlightedUserIdSet.has(node.id);
      }
      return node.id === this.selectedResourceId;
    },
    // True only for the one individually click-selected node (user, resource,
    // or gateway-peer focus) — not the broader role-membership highlight,
    // which can mark many nodes at once and would turn the animated ring into
    // noise.
    nodeFocused(node) {
      if (node.isGateway) return !!(this.selectedPeerId && node.peerId === this.selectedPeerId);
      return node.id === this.selectedUserId || node.id === this.selectedResourceId;
    },
    onResourceNodeClick(node) {
      if (node.isUser || node.isGateway) return;
      this.$emit("resource-click", node.id);
    },
    onNodeHover(kind, node, evt) {
      this.hoveredNode = node;
      this.hoveredKind = kind;
      this.updateHoverPos(evt);
      // Only user/resource nodes are click-selectable — a gateway/hub hover
      // still drives the tooltip card above, just not the activated ring.
      if (kind === "user" || kind === "resource") {
        this.hoverActivated = { type: kind, id: node.id };
      }
    },
    updateHoverPos(evt) {
      const rect = this.$refs.container.getBoundingClientRect();
      this.hoverPos = { x: evt.clientX - rect.left, y: evt.clientY - rect.top };
    },
    onNodeLeave() {
      this.hoveredNode = null;
      this.hoveredKind = null;
      this.hoverActivated = null;
    },
    onCircleEnter(circle) {
      if (circle.kind !== "site") return; // "mobile" isn't a real network — nothing to select
      this.hoverActivated = { type: "circle", id: circle.id };
    },
    onCircleLeave() {
      this.hoverActivated = null;
    },
    onCircleClick(circle) {
      if (circle.kind !== "site") return;
      this.$emit("site-click", circle.id);
    },
    circleFocused(circle) {
      return circle.id === this.selectedSiteId;
    },
    connectedPeersFor(userId) {
      return this.connectedPeersByUserId[userId] || [];
    },
    diamondPath(cx, cy, r) {
      return `M ${cx} ${cy - r} L ${cx + r} ${cy} L ${cx} ${cy + r} L ${cx - r} ${cy} Z`;
    },
    // One color per grant kind so a busy graph reads at a glance instead of
    // every edge blending into the same accent line. Chosen from the
    // existing semantic tokens rather than new hex values, loosely by risk/
    // breadth: role stays the default accent (the common case); type-grant
    // (all resources of a type) and user-direct (one ad-hoc exception) are
    // the two narrower, resource-scoped kinds; site-direct and network-grant
    // both widen a whole CIDR (source and destination side respectively) —
    // network-grant is the broadest of all (ADR-0029 R-189), hence danger.
    edgeColor(kind) {
      switch (kind) {
        case "type-grant": return "var(--success-solid)";
        case "user-direct": return "var(--info-solid)";
        case "site-direct": return "var(--warning-solid)";
        case "network-grant": return "var(--danger-solid)";
        default: return "var(--accent)"; // "role"
      }
    },
  },
  template: `
    <div ref="container" style="position: relative">
      <div class="muted" style="font-size: var(--text-xs); margin-bottom: var(--space-2)">{{ t('atlas.pan_zoom_hint') }}</div>
      <svg ref="svg" :viewBox="'0 0 ' + ${W} + ' ' + ${H}"
           style="width: 100%; height: auto; max-height: 70vh; touch-action: none"
           :style="panning ? 'cursor: grabbing' : ''"
           @pointerleave="dragPointer = null"
           @dblclick="fitToContent">
        <rect x="0" y="0" :width="${W}" :height="${H}" fill="transparent"
              :style="panning ? 'cursor: grabbing' : 'cursor: grab'"
              @pointerdown="onBackgroundPointerDown" />

        <defs>
          <marker v-for="kind in ['role', 'type-grant', 'user-direct', 'site-direct', 'network-grant']"
                  :key="kind" :id="'atlas-arrow-' + kind"
                  markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto">
            <path d="M0,0 L8,4 L0,8 Z" :fill="edgeColor(kind)" />
          </marker>
          <marker id="atlas-arrow-revoke-hover"
                  markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto">
            <path d="M0,0 L8,4 L0,8 Z" fill="var(--danger-solid)" />
          </marker>
        </defs>

        <g :transform="contentTransform">
          <g v-for="circle in layout" :key="circle.id">
            <!-- An external network (partner, reached through the hub's address):
                 a second, outer ring plus the word "extern" under the name, so it
                 reads as "not one of ours" without relying on colour. -->
            <circle v-if="externalSiteIds.has(circle.id)" :cx="circle.cx" :cy="circle.cy" :r="circle.r + 7"
                    fill="none" :stroke="circle.color" stroke-width="1.5" />
            <circle :cx="circle.cx" :cy="circle.cy" :r="circle.r"
                    :fill="(visualHoverTarget && visualHoverTarget.type === 'circle' && visualHoverTarget.id === circle.id) ? 'var(--success-solid)' : circle.color"
                    :fill-opacity="(visualHoverTarget && visualHoverTarget.type === 'circle' && visualHoverTarget.id === circle.id) ? 0.18 : 0.07"
                    :stroke="networkGrantedCircleIds.has(circle.id) ? edgeColor('network-grant') : circle.color"
                    :stroke-width="networkGrantedCircleIds.has(circle.id) ? 3 : 1.5"
                    :stroke-dasharray="networkGrantedCircleIds.has(circle.id) ? '8 5' : (circle.kind === 'mobile' ? '2 4' : null)"
                    :style="circle.kind === 'site' ? 'cursor: pointer' : ''"
                    @pointerenter="onCircleEnter(circle)"
                    @pointerleave="onCircleLeave()"
                    @click="onCircleClick(circle)" />
            <!-- Hover-activation feedback: this circle is what will be
                 granted (drag) or selected (plain hover) if the pointer
                 acts right now. Animated "marching ants" ring, on top of
                 the base circle above. -->
            <circle v-if="visualHoverTarget && visualHoverTarget.type === 'circle' && visualHoverTarget.id === circle.id"
                    :cx="circle.cx" :cy="circle.cy" :r="circle.r + 6"
                    fill="none" stroke="var(--success-solid)" stroke-width="3" stroke-dasharray="10 6"
                    style="pointer-events: none">
              <animate attributeName="stroke-dashoffset" values="32;0" dur="0.8s" repeatCount="indefinite" />
            </circle>
            <!-- Selection ring: this site is the current click-selected focus. -->
            <circle v-if="circleFocused(circle)" :cx="circle.cx" :cy="circle.cy" :r="circle.r + 3"
                    fill="none" stroke="var(--fg1)" stroke-width="1.5" style="pointer-events: none">
              <animate attributeName="r" :values="(circle.r + 3) + ';' + (circle.r + 9) + ';' + (circle.r + 3)"
                       keyTimes="0;0.5;1" calcMode="spline" keySplines="0.42 0 0.58 1;0.42 0 0.58 1"
                       dur="2.2s" repeatCount="indefinite" />
              <animate attributeName="opacity" values="0.55;0.05;0.55"
                       keyTimes="0;0.5;1" calcMode="spline" keySplines="0.42 0 0.58 1;0.42 0 0.58 1"
                       dur="2.2s" repeatCount="indefinite" />
            </circle>
            <text :x="circle.cx" :y="circle.cy - circle.r - (circle.cidr ? 24 : 10)" text-anchor="middle"
                  :fill="circle.color" font-size="13" font-weight="600"
                  style="text-transform: uppercase; letter-spacing: 0.06em">{{ circle.name }}</text>
            <text v-if="circle.cidr" :x="circle.cx" :y="circle.cy - circle.r - 8" text-anchor="middle"
                  fill="var(--fg2)" font-size="11" font-family="var(--font-mono)"><title v-if="circle.cidrExtra">{{ circle.cidrAll }}</title>{{ circle.cidr }}{{ circle.cidrExtra ? ' +' + circle.cidrExtra : '' }}{{ externalSiteIds.has(circle.id) ? ' · ' + t('atlas.site_external') : '' }}</text>
          </g>

          <!-- Under the revoke tool the hovered edge turns red, thick AND
               dashed: red alone is the same red a network grant already
               wears, and a dashed line reads as the connection being cut —
               the one thing a click here would actually do. -->
          <path v-for="line in edgeSplit.lines" :key="line.key" :d="line.path"
                fill="none"
                :stroke="(tool === 'revoke' && hoveredEdgeKey === line.key) ? 'var(--danger-solid)' : edgeColor(line.edge.kind)"
                :stroke-width="(tool === 'revoke' && hoveredEdgeKey === line.key) ? 3.5 : (hoveredEdgeKey === line.key && tool === 'grant') ? 3 : (rowHoverKey === line.key ? 3 : (line.edge.kind === 'network-grant' ? 2.5 : 1.5))"
                :stroke-dasharray="(tool === 'revoke' && hoveredEdgeKey === line.key) ? '5 4' : (line.edge.kind === 'network-grant' ? '8 5' : null)"
                :stroke-opacity="rowHoverKey ? (rowHoverKey === line.key ? 1 : 0.12) : (hoveredEdgeKey === line.key && tool === 'grant') ? 1 : (tool === 'revoke' ? 0.85 : 0.55)"
                :style="(tool === 'revoke' || tool === 'grant') ? 'cursor: pointer' : ''"
                :marker-end="(tool === 'revoke' && hoveredEdgeKey === line.key) ? 'url(#atlas-arrow-revoke-hover)' : ('url(#atlas-arrow-' + line.edge.kind + ')')"
                @pointerenter="onEdgeHover(line.key)"
                @pointerleave="onEdgeLeave()"
                @click="onEdgeClick(line.edge)" />
          <!-- Folded grants: one line per user, site and kind with the number of
               grants it stands for. Each kind keeps its own colour. -->
          <g v-for="grp in edgeSplit.groupLines" :key="'grp-' + grp.key">
            <path :d="grp.path" fill="none" :stroke="edgeColor(grp.kind)" :stroke-width="grp.width"
                  stroke-opacity="0.55" :marker-end="'url(#atlas-arrow-' + grp.kind + ')'">
              <title>{{ t('atlas.edge_group_title', { n: grp.count }) }}</title>
            </path>
            <!-- The line is 1.5–3 px wide, too thin to hover: a transparent
                 12 px stroke over it carries the same tooltip. It sits before
                 the revoke tool's hit areas and the nodes in the document, so
                 both stay on top of it. -->
            <path :d="grp.path" fill="none" stroke="transparent" stroke-width="12" pointer-events="stroke">
              <title>{{ t('atlas.edge_group_title', { n: grp.count }) }}</title>
            </path>
            <text :x="grp.lx" :y="grp.ly" text-anchor="middle" dominant-baseline="central" font-size="10"
                  font-family="var(--font-mono)" fill="var(--fg2)" stroke="var(--canvas)" stroke-width="3"
                  paint-order="stroke">{{ grp.count }}<title>{{ t('atlas.edge_group_title', { n: grp.count }) }}</title></text>
          </g>
          <!-- Under the grant tool a folded line keeps its count tooltip: only lines
               drawn one by one can be asked for their grant chain. -->
          <template v-if="tool === 'revoke' || tool === 'grant'">
            <path v-for="line in (tool === 'revoke' ? edgeLines : edgeSplit.lines)" :key="'hit-' + line.key" :d="line.path"
                  fill="none" stroke="transparent" stroke-width="14"
                  style="cursor: pointer"
                  @pointerenter="onEdgeHover(line.key)"
                  @pointerleave="onEdgeLeave()"
                  @click="onEdgeClick(line.edge)" />
          </template>

          <line v-if="(dragFromUserId || dragFromResourceId) && dragPointer"
                :x1="nodesById.get(dragFromUserId || dragFromResourceId).x" :y1="nodesById.get(dragFromUserId || dragFromResourceId).y"
                :x2="dragPointer.x" :y2="dragPointer.y"
                stroke="var(--accent)" stroke-width="2" stroke-dasharray="4 3" />

          <!-- ADR-0025: the actually-probed hub -> [site-gateway] -> target chain,
               drawn thicker and colored by outcome so it reads as "this exact
               connection was just tested" rather than blending into the
               ordinary grant edges above. Route appears the instant the dialog
               opens (AtlasView synthesizes it client-side — the route itself
               never depends on the probe's outcome), dashed/neutral until the
               first ping result actually lands, then solid green/red. -->
          <g v-if="probeOverlay">
            <path :d="probeOverlay.path" fill="none"
                  :stroke="probePending ? 'var(--fg2)' : (probeReachable ? 'var(--success-solid)' : 'var(--danger-solid)')"
                  :stroke-dasharray="probePending ? '5 4' : null"
                  stroke-width="3" stroke-linecap="round" />
            <text v-if="!probePending" :x="probeOverlay.labelX" :y="probeOverlay.labelY" text-anchor="middle"
                  font-family="var(--font-mono)" font-size="12" font-weight="600"
                  :fill="probeReachable ? 'var(--success-solid)' : 'var(--danger-solid)'"
                  style="paint-order: stroke; stroke: var(--surface); stroke-width: 3px">{{ probeLabel }}</text>
          </g>

          <g v-for="circle in layout" :key="'nodes-' + circle.id">
            <g v-for="node in circle.nodes" :key="node.id"
               :data-resource-id="(!node.isUser && !node.isGateway) ? node.id : null"
               :data-subject-id="(node.isUser || node.isGateway) ? node.id : null"
               :data-subject-kind="node.isGateway ? 'gateway' : (node.isUser ? 'user' : null)"
               :style="(node.isUser || node.isGateway || tool === 'grant') ? 'cursor: grab' : 'cursor: pointer'"
               @pointerdown="onNodePointerDown(node, $event)"
               @click="onResourceNodeClick(node)"
               @pointerenter="onNodeHover(node.isGateway ? 'gateway' : (node.isUser ? 'user' : 'resource'), node, $event)"
               @pointermove="hoveredNode === node && updateHoverPos($event)"
               @pointerleave="onNodeLeave()">
              <circle v-if="nodeFocused(node)" :cx="node.x" :cy="node.y" :r="${NODE_RADIUS}"
                      fill="none" stroke="var(--fg1)" stroke-width="1.5">
                <animate attributeName="r" values="${NODE_RADIUS + 3};${NODE_RADIUS + 9};${NODE_RADIUS + 3}"
                         keyTimes="0;0.5;1" calcMode="spline" keySplines="0.42 0 0.58 1;0.42 0 0.58 1"
                         dur="2.2s" repeatCount="indefinite" />
                <animate attributeName="opacity" values="0.55;0.05;0.55"
                         keyTimes="0;0.5;1" calcMode="spline" keySplines="0.42 0 0.58 1;0.42 0 0.58 1"
                         dur="2.2s" repeatCount="indefinite" />
              </circle>
              <!-- A gateway (site) node is a diamond, never a circle — shape
                   alone must tell it apart from a resource or user node,
                   the same "never color-only" rule the rest of the system
                   applies to status. -->
              <path v-if="node.isGateway" :d="diamondPath(node.x, node.y, ${NODE_RADIUS})"
                    fill="var(--accent)"
                    :fill-opacity="nodeDimmed(node) ? 0.3 : 1"
                    :stroke="nodeHighlighted(node) ? 'var(--fg1)' : 'var(--surface)'"
                    :stroke-width="nodeHighlighted(node) ? 3 : 2" />
              <circle v-else :cx="node.x" :cy="node.y" :r="${NODE_RADIUS}"
                      :fill="(!node.isUser && visualHoverTarget && visualHoverTarget.type === 'resource' && visualHoverTarget.id === node.id) ? 'var(--success-solid)' : (node.isUser && visualHoverTarget && visualHoverTarget.type === 'user' && visualHoverTarget.id === node.id) ? 'var(--success-solid)' : (node.isUser ? 'var(--accent)' : circle.color)"
                      :fill-opacity="nodeDimmed(node) ? 0.3 : 1"
                      :stroke="nodeHighlighted(node) ? 'var(--fg1)' : 'var(--surface)'"
                      :stroke-width="nodeHighlighted(node) ? 3 : 2" />
              <!-- Hover-activation feedback: this node is what will be granted
                   (drag) or selected (plain hover) if the pointer acts now. -->
              <circle v-if="!node.isGateway && visualHoverTarget && visualHoverTarget.type === (node.isUser ? 'user' : 'resource') && visualHoverTarget.id === node.id"
                      :cx="node.x" :cy="node.y" :r="${NODE_RADIUS + 5}"
                      fill="none" stroke="var(--success-solid)" stroke-width="2" stroke-dasharray="5 4">
                <animate attributeName="stroke-dashoffset" values="18;0" dur="0.6s" repeatCount="indefinite" />
              </circle>
              <!-- Connected-peer indicator (ADR-0025 follow-up): a small badge, not a
                   recolored node — the node's own fill already carries meaning (dimmed/
                   highlighted/focused) and shape alone tells user/gateway/resource apart
                   per the app's "never color-only" rule; this is a supplementary "is
                   anyone actually home right now" signal on top, with its own tooltip
                   text above and a name-label suffix below so it's not color-only either. -->
              <circle v-if="(node.isUser && connectedUserIdSet.has(node.id)) || (node.isGateway && node.peerId && connectedGatewayPeerIdSet.has(node.peerId))"
                      :cx="node.x + ${NODE_RADIUS} * 0.68" :cy="node.y + ${NODE_RADIUS} * 0.68" r="5"
                      fill="var(--success-solid)" stroke="var(--surface)" stroke-width="1.5" />
              <text :x="node.x" :y="node.y + ${NODE_RADIUS} + 14" text-anchor="middle"
                    fill="var(--fg2)" font-size="11">{{ node.name }}{{ ((node.isUser && connectedUserIdSet.has(node.id)) || (node.isGateway && node.peerId && connectedGatewayPeerIdSet.has(node.peerId))) ? ' •' : '' }}</text>
            </g>
          </g>

          <!-- The Hub itself (2026-08-22 feedback): a square, not a circle or
               diamond, so its shape alone is enough to tell it apart from a
               user/resource node or a site's gateway peer — no click/drag
               behavior of its own, it's the fixed origin every probe starts
               from, never a grant subject or a probe target. -->
          <g v-for="hub in hubNodes" :key="hub.id" style="cursor: default"
             @pointerenter="onNodeHover('hub', { id: hub.id, name: hub.name, central: hub.central }, $event)"
             @pointermove="hoveredKind === 'hub' && updateHoverPos($event)"
             @pointerleave="onNodeLeave()">
            <!-- Which networks this hub serves — only drawn once there is more
                 than one hub, since a single hub serves everything. -->
            <template v-if="hubNodes.length > 1">
              <path v-for="c in hub.circles" :key="c.id" :d="hubLinkPath(hub, c)" fill="none"
                    stroke="var(--border-strong)" stroke-width="1" stroke-dasharray="3 4" />
            </template>
            <rect :x="hub.x - ${HUB_SIZE}" :y="hub.y - ${HUB_SIZE}"
                  :width="${HUB_SIZE * 2}" :height="${HUB_SIZE * 2}" rx="4"
                  fill="var(--surface)" stroke="var(--fg1)" stroke-width="2" />
            <text :x="hub.x" :y="hub.y + 4" text-anchor="middle"
                  fill="var(--fg1)" font-size="11" font-weight="700"
                  style="text-transform: uppercase; letter-spacing: 0.05em">{{ hub.central ? t('atlas.diagnostics_hop_hub') : t('atlas.edge_hub_short') }}</text>
            <text v-if="!hub.central" :x="hub.x" :y="hub.y - ${HUB_SIZE} - 6" text-anchor="middle"
                  fill="var(--fg2)" font-size="11">{{ hub.name }}</text>
          </g>
        </g>
      </svg>

      <div style="position: absolute; right: 10px; bottom: 10px; display: flex; flex-direction: column; gap: 2px">
        <button type="button" class="btn btn-ghost btn-sm" :disabled="!canZoomIn" @click="zoomInBtn"
                :title="t('atlas.zoom_in')" style="width: 28px; height: 28px; padding: 0; font-size: var(--text-md)">+</button>
        <button type="button" class="btn btn-ghost btn-sm" :disabled="!canZoomOut" @click="zoomOutBtn"
                :title="t('atlas.zoom_out')" style="width: 28px; height: 28px; padding: 0; font-size: var(--text-md)">−</button>
        <button type="button" class="btn btn-ghost btn-sm" @click="fitToContent"
                :title="t('atlas.zoom_reset')" style="width: 28px; height: 28px; padding: 0; font-size: 10px">⟲</button>
      </div>

      <div v-if="hoveredNode" class="card card-pad" style="position: absolute; pointer-events: none; z-index: 10; min-width: 200px; box-shadow: var(--shadow-lg, 0 8px 24px rgba(0,0,0,0.18))"
           :style="{ left: (hoverPos.x + 16) + 'px', top: (hoverPos.y + 16) + 'px' }">
        <div style="font-weight: 600; margin-bottom: var(--space-2)">{{ hoveredNode.name }}</div>

        <div v-if="hoveredKind === 'resource'" style="display: grid; grid-template-columns: auto auto; gap: 2px var(--space-3); font-size: var(--text-xs)">
          <span class="muted">{{ t('atlas.tooltip_site') }}</span><span>{{ hoveredNode.siteName }}</span>
          <template v-if="hoveredNode.siteCidr">
            <span class="muted">{{ t('atlas.tooltip_network') }}</span><span class="mono">{{ hoveredNode.siteCidr }}</span>
          </template>
          <template v-if="hoveredNode.ip">
            <span class="muted">{{ t('atlas.tooltip_ip') }}</span><span class="mono">{{ hoveredNode.ip }}</span>
          </template>
          <span class="muted">{{ t('atlas.tooltip_type') }}</span><span>{{ hoveredNode.type }}</span>
          <template v-if="hoveredNode.description">
            <span class="muted">{{ t('atlas.tooltip_description') }}</span><span>{{ hoveredNode.description }}</span>
          </template>
        </div>

        <!-- Site-gateway node (ADR-0025): network + gateway peer + its own live
             connection status, the same "who's actually home" question a user
             node's card answers, just for the site's router instead of a person. -->
        <div v-else-if="hoveredKind === 'gateway'" style="font-size: var(--text-xs)">
          <div style="display: grid; grid-template-columns: auto auto; gap: 2px var(--space-3); margin-bottom: var(--space-2)">
            <template v-if="hoveredNode.cidr">
              <span class="muted">{{ t('atlas.tooltip_network') }}</span><span class="mono">{{ hoveredNode.cidr }}</span>
            </template>
            <template v-if="hoveredNode.peerName">
              <span class="muted">{{ t('atlas.tooltip_gateway_peer') }}</span><span>{{ hoveredNode.peerName }}</span>
            </template>
          </div>
          <div v-if="!hoveredNode.peerId && externalSiteIds.has(hoveredNode.id)" class="muted">{{ t('atlas.tooltip_via_hub') }}</div>
          <div v-else-if="!hoveredNode.peerId" class="muted">{{ t('atlas.tooltip_no_gateway') }}</div>
          <template v-else>
            <div style="margin-bottom: var(--space-2)">
              {{ connectedGatewayPeerIdSet.has(hoveredNode.peerId) ? t('atlas.tooltip_connected') : t('atlas.tooltip_disconnected') }}
            </div>
            <div v-if="gatewayPeerLiveById[hoveredNode.peerId]" style="display: grid; grid-template-columns: auto auto; gap: 2px var(--space-3)">
              <span class="muted">{{ t('atlas.tooltip_ip') }}</span><span class="mono">{{ gatewayPeerLiveById[hoveredNode.peerId].assignedIp || gatewayPeerLiveById[hoveredNode.peerId].assignedIpv6 || '—' }}</span>
            </div>
          </template>
        </div>

        <!-- User node: connection status plus every currently-connected device's
             own tunnel IP — a user with two online devices (laptop + phone) lists
             both, not just the one behind the "•" indicator on the diagram. -->
        <div v-else-if="hoveredKind === 'user'" style="font-size: var(--text-xs)">
          <div style="margin-bottom: var(--space-2)">
            {{ connectedUserIdSet.has(hoveredNode.id) ? t('atlas.tooltip_connected') : t('atlas.tooltip_disconnected') }}
          </div>
          <div v-if="connectedPeersFor(hoveredNode.id).length > 0" style="display: grid; grid-template-columns: auto auto; gap: 2px var(--space-3)">
            <template v-for="peer in connectedPeersFor(hoveredNode.id)" :key="peer.id">
              <span class="muted">{{ peer.name || peer.id }}</span><span class="mono">{{ peer.assignedIp || peer.assignedIpv6 || '—' }}</span>
            </template>
          </div>
        </div>

        <!-- Hub node: its own tunnel address(es) — the origin of every probe. -->
        <div v-else-if="hoveredKind === 'hub' && hoveredNode && hoveredNode.central === false" style="font-size: var(--text-xs)">
          <div class="muted">{{ t('atlas.edge_hub_tooltip') }}</div>
        </div>
        <div v-else-if="hoveredKind === 'hub'" style="display: grid; grid-template-columns: auto auto; gap: 2px var(--space-3); font-size: var(--text-xs)">
          <span class="muted">{{ t('atlas.tooltip_ip4') }}</span><span class="mono">{{ hubIp4 || '—' }}</span>
          <span class="muted">{{ t('atlas.tooltip_ip6') }}</span><span class="mono">{{ hubIp6 || '—' }}</span>
        </div>
      </div>
    </div>
  `,
});
