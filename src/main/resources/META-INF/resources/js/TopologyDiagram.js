import { resourceColumns, maxRowsPerColumn } from "/js/resourceColumns.js";
import { defineComponent } from "vue";
import { PATHS as ICON_PATHS } from "/js/Icons.js";
import { t, relativeTime } from "/js/i18n.js";
import { BUTTON_ZOOM_STEP, zoomKey } from "/js/diagramZoom.js";
import { angleAt, freeArcAngles, radialPeerLabel, SPOKE_CLEARANCE, PARTNER_SPOKE_CLEARANCE } from "/js/ringAngles.js";

// Three-tier radial topology with nested collapse/expand (issue #24):
//   Hub (circle) → gateway peers (router-shaped box) + direct networks (box)
//                → networks grouped under an expanded gateway (box)
//                → resources of an expanded network (circle, leaf)
// A gateway node groups every site that shares its gatewayPeerId — e.g. five
// networks routed through the same site router render as one hub spoke that
// fans out into five network boxes on click, instead of five independent
// spokes. Sites with no gateway stay direct hub spokes, rendered the same box
// shape so "network" always looks the same regardless of how it's reached.
// Type-filter chips narrow which resources count / appear.

const W = 720;
const H = 480;
const CX = W / 2;   // hub center X
const CY = H / 2;   // hub center Y
const HUB_R = 30;
const FIRST_RING = 150;          // hub → gateway peers + direct networks
const NETWORK_RING_OFFSET = 90;  // gateway → its grouped networks
const NODE_HALF_W = 24;          // gateway/network box half-width
const NODE_HALF_H = 14;          // gateway/network box half-height
const NODE_RX = 8;
// Resources of an expanded network render as a "netzplan"-style row list —
// a vertical stack of icon+name rows off a tree spine — instead of a
// circular fan. A fan of circular nodes reads fine for a handful of
// resources but turns into an unreadable starburst well before 20-30 (the
// exact case flagged in TODO.md's "Darstellung bei sehr vielen Ressourcen"),
// where a plain scrollable-feeling list stays legible at any count.
// topology-resource-ring: row height/icon radius bumped from 22/8 to 32/10
// (decided against the brief's proposed radius 14, which would have forced
// 40px rows under the existing row-height-follows-icon-size rule — 10/32 is
// still more generous than before without that knock-on change).
const RESOURCE_ROW_H = 32;       // vertical spacing between resource rows
const RESOURCE_ICON_R = 10;      // small icon circle at the start of each row
const RESOURCE_LIST_GAP = 50;    // network box edge → row icons, horizontal
const RESOURCE_SPINE_GAP = 22;   // network box edge → the vertical tree spine
const RESOURCE_LABEL_W = 130;    // approx label width, for viewBox sizing only
// Advance per glyph of .node-label (var(--font-mono) at 11px). Used where the
// drawn width has to match what is actually there — the backdrop panel —
// rather than reserve a safe maximum.
const LABEL_CHAR_W = 6.6;
// Clear space between the expanded network's box and the resource panel, so
// the box and its branch line stay legible instead of butting against it.
const NODE_GAP = 14;
const RESOURCE_TREE_CORNER_R = 8; // corner radius where a branch leaves the spine
// topology-expanded-site-columns: pitch between columns once a site's
// resources wrap past one column — icon width plus the label's own
// approximate width, so a column's labels never run into the next column's
// icons.
const RESOURCE_COLUMN_PITCH = RESOURCE_LABEL_W + RESOURCE_ICON_R * 2;
const LIVE_DOT_R = 4;
const LIVE_DOT_ORBIT = 78; // inside FIRST_RING, but far enough out for a name+IP label under the dot
// topology-peer-detail-levels: three tiers by peer count, matching the
// backend's TOPOLOGY_LIVE_PEER_CAP (40) — beyond that the backend itself
// stops shipping individual peers, so "orbit" and "collapsed" must share
// that exact boundary or the diagram would silently under-report.
const PEER_TIER1_MAX = 8;   // "wenige Peers" — device icon + status ring each
const PEER_TIER2_MAX = 40;  // "viele Peers" — small dots on an orbit, hover for detail
const PEER_ICON_R = 11;     // tier-1 device icon radius — bigger than a live dot, smaller than a resource row
// Tier-1 orbit. Wider than LIVE_DOT_ORBIT because each icon carries a name
// and an IP: at 78 two neighbours' labels (≈86 px for "iphone-thomas") ran
// into each other, and anything on the lower diagonals sat on the hub's own
// label. 100 keeps an icon straight below clear of that label block, gives
// eight peers squeezed between three spokes enough vertical room for their
// two-line labels, and still leaves room before the first ring at FIRST_RING.
const PEER_ICON_ORBIT = 100;
// Directions the hub's own peers keep away from (peer-orbit-free-arcs):
// the spokes to first-ring networks — a peer on a spoke sits on its line and
// beside its box — and the sector below the hub, where its name and endpoint
// are written. Half-widths in radians.
const HUB_LABEL_ANGLE = Math.PI / 2;         // straight down
const HUB_LABEL_CLEARANCE = 0.94;            // ≈54° either side: 36°…144°
const PEER_SUMMARY_DIST = FIRST_RING - 40; // tier-3 collapsed node position, inside the site/gateway ring

// edge-hub-radial-topology: edge hubs render as small secondary hub nodes of
// their own, each with its own local fan of the peers that dial it — a second center,
// but a LOCAL one (polar around the edge hub's own x/y, not CX/CY), not a
// structural rework of the hub-centric layout math above. Placed on a ring
// further out than anything else so an edge hub's own fan never collides
// with the gateway/network ring or an expanded network's resource columns.
const EDGE_HUB_RING = FIRST_RING + NETWORK_RING_OFFSET + 60;
const EDGE_HUB_R = HUB_R * 0.55;          // smaller than the central hub — visually subordinate
const EDGE_HUB_PEER_ORBIT = 44;           // local radius for the peers that dial this edge (dots)
const EDGE_HUB_PEER_ICON_ORBIT = 66;      // same, when they are drawn as icons with a name and an IP
// A site assigned to an edge hub (Site.edgeHubId) renders under that edge
// hub, never under the central hub — same gateway/direct-network two-tier
// structure as the center (gatewayGroups/directSites/expandedGatewayNetworkLayout),
// just scaled down and measured from the edge hub's own x/y instead of
// CX/CY. Smaller ring than FIRST_RING: an edge hub typically owns a
// handful of sites, not the whole install's.
const EDGE_HUB_FIRST_RING = 70;
const EDGE_HUB_NETWORK_RING_OFFSET = 55;

// The viewBox fits tightly around whatever's on screen (see contentBBox) but
// is capped here so a big topology doesn't shrink nodes/labels into
// unreadable specks — past this size the viewBox stops growing and the user
// drags to pan across the (larger) content instead.
const MAX_VIEW_W = 900;
const MAX_VIEW_H = 620;
const PAN_SLACK = 40; // a little overscroll room at the content's own edges
// topology-zoom-pan: zoom is relative to the capped window above — 1 is the
// readable default, below 1 shows more of a large diagram (down to all of it,
// see fitZoom), above 1 magnifies.
const MAX_ZOOM = 4;
const DRAG_THRESHOLD_PX = 4; // pointer movement before a press counts as a pan, not a click
// contentBBox pads the tight content bounds by this much on all four sides —
// also reused by the "click to expand" corner hint below, which used to sit
// on its own tighter 12px inset. That mismatch (12 vs this 24) was the
// diagram's actual "not centered" bug: the bbox math itself was already
// symmetric (proven — see contentBBox), but the hint text hugged the
// bottom-right corner closer than any real node/label ever could, making
// the bottom of the canvas visibly more cramped than the top in the default
// (nothing expanded) view where the hint is shown.
const CONTENT_PAD = 24;

const ALL_TYPES = [
  { key: "computer",   labelKey: "resources.type_computer" },
  { key: "nas",        labelKey: "resources.type_nas" },
  { key: "printer",    labelKey: "resources.type_printer" },
  { key: "router",     labelKey: "resources.type_router" },
  { key: "camera",     labelKey: "resources.type_camera" },
  { key: "iot",        labelKey: "resources.type_iot" },
  { key: "virt-host",  labelKey: "resources.type_virt" },
  { key: "management", labelKey: "resources.type_mgmt" },
  { key: "other",      labelKey: "resources.type_other" },
];

/** Fan `count` children around `baseAngle`, same spread rule for every tier.
 * The span grows with `count` up to just short of a full circle — a fixed
 * 120° cap crushed busy sites (20+ resources) into an unreadable, heavily
 * overlapping stack instead of actually fanning out. */
function fanAngles(baseAngle, count) {
  if (count === 0) return [];
  if (count === 1) return [baseAngle];
  const MAX_SPAN = 2 * Math.PI * 0.92; // leave a gap back toward the parent link
  const arcSpan = Math.min(MAX_SPAN, (count - 1) * 0.35 + 0.3);
  const arcStart = baseAngle - arcSpan / 2;
  const step = arcSpan / (count - 1);
  return Array.from({ length: count }, (_, i) => arcStart + i * step);
}


/**
 * The box a peer icon with its two label lines takes up (the diagram's bounding box must
 * contain it, or panning and the viewBox clip it). Dots, which carry no label, are the
 * dot's radius.
 */
function peerExtent(d) {
  if (!d.label) {
    return [{ x: d.x - LIVE_DOT_R, y: d.y - LIVE_DOT_R }, { x: d.x + LIVE_DOT_R, y: d.y + LIVE_DOT_R + 4 }];
  }
  const w = Math.max((d.peer.name || "").length * 6.0, (d.sub || "").length * 5.4);
  const l = d.label;
  const lx0 = l.anchor === "middle" ? d.x - w / 2 : l.anchor === "start" ? d.x + l.x : d.x + l.x - w;
  return [
    { x: Math.min(d.x - PEER_ICON_R, lx0), y: d.y + Math.min(-PEER_ICON_R, l.nameY - 10) },
    { x: Math.max(d.x + PEER_ICON_R, lx0 + w), y: d.y + Math.max(PEER_ICON_R, l.ipY + 3) },
  ];
}

function polar(angle, dist) {
  return { x: CX + dist * Math.cos(angle), y: CY + dist * Math.sin(angle) };
}

// Same as polar(), but around an arbitrary center — used to fan an edge
// hub's own peers around ITS x/y instead of the diagram's CX/CY.
function localPolar(cx, cy, angle, dist) {
  return { x: cx + dist * Math.cos(angle), y: cy + dist * Math.sin(angle) };
}

// Quadratic-bezier path between two points, bowed to one side — gives the
// hub's spokes a mindmap-style swoop instead of ruler-straight lines. The
// resource list below a network stays straight-line "netzplan" style on
// purpose (see RESOURCE_* comment); this is only for the radial hub/gateway/
// network spokes and the live-peer lines fanning off the hub.
const CURVE_BOW = 0.24;
function curvePath(x1, y1, x2, y2, bow = CURVE_BOW) {
  const dx = x2 - x1, dy = y2 - y1;
  const dist = Math.hypot(dx, dy) || 1;
  const mx = (x1 + x2) / 2, my = (y1 + y2) / 2;
  const cx = mx + (-dy / dist) * dist * bow;
  const cy = my + (dx / dist) * dist * bow;
  return `M ${x1} ${y1} Q ${cx} ${cy} ${x2} ${y2}`;
}

// Path through a list of axis-aligned points, each interior corner rounded
// to radius `r` (clamped to half the shorter of its two adjacent segments,
// so a tight corner never overshoots past the next point). A quadratic
// bezier through the exact corner point is a close enough approximation of
// a circular fillet at this scale and far simpler than computing an
// elliptical-arc sweep flag for each of the four possible turn directions.
// Degenerates cleanly to a straight line when two consecutive points
// coincide (topology-resource-ring's "a single resource needs no spine at
// all" case) — the zero-length segment just produces a zero-radius corner.
function roundedOrthogonalPath(points, r) {
  if (points.length < 2) return "";
  if (points.length === 2) return `M${points[0].x},${points[0].y} L${points[1].x},${points[1].y}`;
  let d = `M${points[0].x},${points[0].y}`;
  for (let i = 1; i < points.length - 1; i++) {
    const prev = points[i - 1], cur = points[i], next = points[i + 1];
    const segIn = Math.hypot(cur.x - prev.x, cur.y - prev.y);
    const segOut = Math.hypot(next.x - cur.x, next.y - cur.y);
    const rr = Math.min(r, segIn / 2, segOut / 2);
    const inPoint = rr === 0 ? cur : {
      x: cur.x + ((prev.x - cur.x) / segIn) * rr,
      y: cur.y + ((prev.y - cur.y) / segIn) * rr,
    };
    const outPoint = rr === 0 ? cur : {
      x: cur.x + ((next.x - cur.x) / segOut) * rr,
      y: cur.y + ((next.y - cur.y) / segOut) * rr,
    };
    d += ` L${inPoint.x},${inPoint.y} Q${cur.x},${cur.y} ${outPoint.x},${outPoint.y}`;
  }
  const last = points[points.length - 1];
  d += ` L${last.x},${last.y}`;
  return d;
}

// topology-partner-arrow: whether external networks ("partners") are drawn.
// Per browser, on by default; storage can be blocked, so every access is guarded.
const PARTNER_PREF_KEY = "islandr.topology.showPartners";
function loadShowPartners() {
  try { return localStorage.getItem(PARTNER_PREF_KEY) !== "0"; } catch (e) { return true; }
}
function saveShowPartners(on) {
  try { localStorage.setItem(PARTNER_PREF_KEY, on ? "1" : "0"); } catch (e) { /* not remembered */ }
}

export default defineComponent({
  name: "TopologyDiagram",
  props: {
    sites:            { type: Array,  required: true },
    resources:        { type: Array,  required: true },
    livePeers:        { type: Array,  default: () => [] },
    // topology-peer-detail-levels: uncapped connected/stale/disconnected
    // totals behind livePeers — null from callers that don't track peers at
    // all (the portal, which passes the user's own few devices).
    peerStatusCounts: { type: Object,  default: null },
    resourceOverflow: { type: Number, default: 0 },
    endpoint:         { type: String, default: "" },
    hubLabel:         { type: String, default: "" },
    // edge-hub-radial-topology: { id, name, enabled } per EdgeHub — same
    // list the world map already renders (DashboardDto.TopologyHub),
    // reused here as secondary hub nodes with their own peer fan.
    edgeHubs:         { type: Array, default: () => [] },
    // Portal (self-service) reuse of this component (#43): gateway tunnel IP
    // and raw handshake timestamp are Admin-register technical detail the
    // backend already omits for portal callers — this only swaps the
    // *wording* of the connected/disconnected fallback text so "Handshake"
    // never appears in the end-user-facing tooltip.
    portal:           { type: Boolean, default: false },
  },
  emits: ["site", "resource"],
  data() {
    return {
      expandedGatewayId: null,
      expandedSiteId: null,
      activeTypes: new Set(),
      showPartners: loadShowPartners(),
      panX: 0,
      panY: 0,
      zoom: 1,
      dragging: false,
      dragStartPointer: null,
      dragStartPan: null,
      _pendingPointerId: null,
      _pendingTarget: null,
      tooltip: null,         // { resource, reachability, x, y }
      networkTooltip: null,  // { site, x, y }
      gatewayTooltip: null,  // { gateway, x, y }
      peerTooltip: null,     // { peer, x, y } — topology-peer-detail-levels tier 2 hover
      edgeHubTooltip: null,  // { hub, x, y } — edge-hub-radial-topology
      // Uncapped resource lists fetched on demand when a drilled-into site's
      // resources didn't make the diagram-wide TOPOLOGY_RESOURCE_CAP in the
      // main payload. siteId -> TopologyResource[].
      siteResourceCache: {},
      siteResourceLoading: null,
    };
  },
  computed: {
    presentTypes() {
      const seen = new Set(this.resources.map((r) => r.type || "computer"));
      return ALL_TYPES.filter((ty) => seen.has(ty.key));
    },
    // Per-type counts for the filter chips (icon + count, Unifi Site
    // Manager-style) — same `resources` list/cap caveat as filteredResourceCount
    // below: undercounts a type once any of its resources fall outside the
    // diagram-wide TOPOLOGY_RESOURCE_CAP, fine for a filter-bar hint.
    typeCounts() {
      const counts = new Map();
      for (const r of this.resources) {
        const key = r.type || "computer";
        counts.set(key, (counts.get(key) || 0) + 1);
      }
      return counts;
    },
    filteredResources() {
      if (this.activeTypes.size === 0) return this.resources;
      return this.resources.filter((r) => this.activeTypes.has(r.type || "computer"));
    },
    // Counted from `resources`, which the backend caps at TOPOLOGY_RESOURCE_CAP
    // for the whole diagram (DashboardResource) — a network whose resources
    // didn't make the cap undercounts here even though it has real resources.
    // Only trustworthy as a per-site count once a type filter is active, where
    // there's no backend-supplied filtered count to fall back on. See
    // countForSite(), which prefers the accurate unfiltered backend count.
    filteredResourceCount() {
      const counts = new Map();
      for (const r of this.filteredResources) {
        counts.set(r.siteId, (counts.get(r.siteId) || 0) + 1);
      }
      return counts;
    },
    // A site assigned to a rendered edge hub (Site.edgeHubId) belongs there,
    // not at the center — edge-hub-radial-topology: the same "never drawn
    // twice, never drawn at the wrong hub" rule already applied to peers
    // (centralLivePeers) applies to sites too.
    centralSites() {
      return this.sites.filter((s) => !s.edgeHubId || !this.edgeHubById.has(s.edgeHubId));
    },
    // Sites sharing a gatewayPeerId collapse into one hub spoke (a router-shaped
    // node) that fans into its member networks on click. Shared with the
    // per-edge-hub version below (edgeHubGatewayLayout) via groupSitesByGateway.
    gatewayGroups() {
      return this.groupSitesByGateway(this.centralSites);
    },
    directSites() {
      return this.centralSites.filter((s) => !s.gatewayPeerId
        && (this.showPartners || s.kind !== "external"));
    },
    hasPartners() {
      return this.centralSites.some((s) => s.kind === "external");
    },
    // First-ring hub spokes: one per gateway group, one per direct (ungated) network.
    gatewayLayout() {
      const total = this.gatewayGroups.length + this.directSites.length;
      const central = this.gatewayGroups.map((gw, i) => {
        const angle = angleAt(i, total);
        const { x, y } = polar(angle, FIRST_RING);
        return { gateway: gw, angle, x, y, expanded: gw.gatewayPeerId === this.expandedGatewayId,
                 centerX: CX, centerY: CY, ring: FIRST_RING, isCentral: true };
      });
      return [...central, ...this.edgeHubGatewayLayout];
    },
    directNetworkLayout() {
      const total = this.gatewayGroups.length + this.directSites.length;
      const central = this.directSites.map((s, i) => {
        const angle = angleAt(this.gatewayGroups.length + i, total);
        const { x, y } = polar(angle, FIRST_RING);
        const count = this.countForSite(s);
        return { site: s, angle, x, y, dist: FIRST_RING, count, expanded: s.id === this.expandedSiteId,
                 parentX: CX, parentY: CY };
      });
      return [...central, ...this.edgeHubDirectNetworkLayout];
    },
    // edge-hub-radial-topology: the same gateway/direct-network split as the
    // center, scoped per edge hub and measured from that hub's own x/y
    // instead of CX/CY. The local ring grows with the hub's own item count
    // (bug report 2026-10-19: a fixed EDGE_HUB_FIRST_RING packed every one
    // of an edge hub's own sites into the same small circle regardless of
    // how many there were, overlapping into an unreadable cluster once a
    // hub owned more than a handful — the central ring never hit this
    // because FIRST_RING's much larger circumference had slack the fixed
    // local radius didn't).
    edgeHubNetworkGroups() {
      return this.edgeHubLayout.map((item) => {
        const hubSites = this.sites.filter((s) => s.edgeHubId === item.hub.id);
        const groups = this.groupSitesByGateway(hubSites);
        const directs = hubSites.filter((s) => !s.gatewayPeerId);
        const total = groups.length + directs.length;
        const ring = Math.max(EDGE_HUB_FIRST_RING, total * 10);
        return { item, groups, directs, total, ring };
      });
    },
    edgeHubGatewayLayout() {
      const out = [];
      for (const { item, groups, total, ring } of this.edgeHubNetworkGroups) {
        groups.forEach((gw, i) => {
          const angle = angleAt(i, total);
          const { x, y } = localPolar(item.x, item.y, angle, ring);
          out.push({ gateway: gw, angle, x, y, expanded: gw.gatewayPeerId === this.expandedGatewayId,
                     centerX: item.x, centerY: item.y, ring, hubId: item.hub.id });
        });
      }
      return out;
    },
    edgeHubDirectNetworkLayout() {
      const out = [];
      for (const { item, groups, directs, total, ring } of this.edgeHubNetworkGroups) {
        directs.forEach((s, i) => {
          const angle = angleAt(groups.length + i, total);
          const { x, y } = localPolar(item.x, item.y, angle, ring);
          const count = this.countForSite(s);
          out.push({ site: s, angle, x, y, dist: ring, count,
                     expanded: s.id === this.expandedSiteId, parentX: item.x, parentY: item.y, hubId: item.hub.id });
        });
      }
      return out;
    },
    // Networks belonging to the currently expanded gateway, fanned around
    // whichever center that gateway itself belongs to (gwItem.centerX/Y) —
    // CX/CY for a central gateway, an edge hub's own x/y for one of its own
    // (edge-hub-radial-topology generalized this from a CX/CY-only fan).
    expandedGatewayNetworkLayout() {
      if (!this.expandedGatewayId) return [];
      const gwItem = this.gatewayLayout.find((g) => g.gateway.gatewayPeerId === this.expandedGatewayId);
      if (!gwItem) return [];
      const memberSites = gwItem.gateway.sites;
      const angles = fanAngles(gwItem.angle, memberSites.length);
      const ringOffset = gwItem.isCentral ? NETWORK_RING_OFFSET : EDGE_HUB_NETWORK_RING_OFFSET;
      const dist = gwItem.ring + ringOffset;
      return memberSites.map((s, i) => {
        const { x, y } = localPolar(gwItem.centerX, gwItem.centerY, angles[i], dist);
        const count = this.countForSite(s);
        return { site: s, angle: angles[i], x, y, dist, count, expanded: s.id === this.expandedSiteId,
                 parentX: gwItem.x, parentY: gwItem.y };
      });
    },
    // Every network box currently on screen — direct spokes plus whichever
    // gateway's group is expanded. Resource fan-out anchors into this list.
    visibleNetworks() {
      return [...this.directNetworkLayout, ...this.expandedGatewayNetworkLayout];
    },
    // One row per resource, stacked vertically off the expanded network's
    // box — see the RESOURCE_* comment above. Extends toward whichever side
    // of the hub the network box is already on (dir), so the list grows away
    // from the hub/other spokes instead of back over them.
    //
    // topology-expanded-site-columns: wraps into multiple columns once a
    // single column would run past the capped viewBox height — one column
    // at the full TOPOLOGY_RESOURCE_CAP (24) used to overlay the hub and
    // neighboring nodes. Rows per column come from the first ring (resourceColumns.js),
    // so a small window and a large one wrap at the same row count. Columns are balanced
    // (evenly split across the computed column count) rather than "fill the
    // first column to the brim, spill the rest" — every column ends up a
    // similar height, easier to scan. Each row carries its own `col` and
    // `spineX` so resourceBranchPath can draw a separate tree per column.
    resourceLayout() {
      if (!this.expandedSiteId) return [];
      const net = this.visibleNetworks.find((n) => n.site.id === this.expandedSiteId);
      if (!net) return [];
      const cached = this.siteResourceCache[this.expandedSiteId];
      let list = cached
        ? (this.activeTypes.size === 0 ? cached : cached.filter((r) => this.activeTypes.has(r.type || "computer")))
        : this.filteredResources.filter((r) => r.siteId === this.expandedSiteId);
      if (list.length === 0) return [];
      const dir = net.x >= CX ? 1 : -1;
      // topology-resource-ring: gateway liveness, not a per-resource check —
      // "Mein Zugang" uses the same source since myaccess-reachability-indicator
      // (null = no gateway configured for this site, i.e. unknown rather than
      // down). net.site is the raw SiteDto, carrying gatewayOnline regardless
      // of whether this network is a direct spoke or grouped under a gateway.
      const gatewayOnline = net.site.gatewayOnline;

      // topology-expanded-columns: a column is no taller than the first ring —
      // 17 rows used to be one column of 17, a tall narrow diagram in a wide card.
      const { numCols, rowsPerCol } = resourceColumns(
        list.length, maxRowsPerColumn(FIRST_RING, RESOURCE_ROW_H, MAX_VIEW_H, CONTENT_PAD));

      const out = [];
      for (let col = 0; col < numCols; col++) {
        const colItems = list.slice(col * rowsPerCol, (col + 1) * rowsPerCol);
        if (colItems.length === 0) continue;
        const totalH = colItems.length * RESOURCE_ROW_H;
        const startY = net.y - totalH / 2 + RESOURCE_ROW_H / 2;
        const iconX = net.x + dir * (NODE_HALF_W + RESOURCE_LIST_GAP + col * RESOURCE_COLUMN_PITCH);
        const spineX = net.x + dir * (NODE_HALF_W + RESOURCE_SPINE_GAP + col * RESOURCE_COLUMN_PITCH);
        colItems.forEach((r, i) => {
          out.push({
            resource: r, netX: net.x, netY: net.y, dir, gatewayOnline, col, spineX,
            x: iconX, y: startY + i * RESOURCE_ROW_H,
          });
        });
      }
      return out;
    },
    // A y clear of every row in every column — one row-height above the
    // topmost row across the whole fan, not just one column. Used only by
    // columns past the first to detour around column 0's icons instead of
    // cutting through them (see resourceBranchPath).
    resourceColumnBypassY() {
      if (this.resourceLayout.length === 0) return null;
      const ys = this.resourceLayout.map((r) => r.y);
      return Math.min(...ys) - RESOURCE_ROW_H;
    },
    // edge-hub-radial-topology follow-up (bug report 2026-10-19,
    // screenshot): dimming an unrelated edge hub to 0.35 opacity (see
    // nodeFocusStyle/edgeHubIsRelevant) wasn't enough once a drilled-into
    // network's resource list and an edge hub's own position genuinely
    // overlap on screen — the dimmed hub still showed through the resource
    // rows. An opaque backdrop the same color as the card itself, sized to
    // the resource fan's own bounding box, fully occludes whatever sits
    // behind it instead — same idea as a dialog backdrop, scoped to just
    // this area rather than the whole diagram. Drawn before the branch
    // lines/rows in the template so they paint on top of it, not under.
    resourceBackdropRect() {
      if (this.resourceLayout.length === 0) return null;
      const pts = [];
      for (const item of this.resourceLayout) {
        const iconEdge = item.dir > 0 ? item.x - RESOURCE_ICON_R : item.x + RESOURCE_ICON_R;
        // The label's real width, not RESOURCE_LABEL_W. That constant is a
        // deliberate over-estimate for column pitch and viewBox padding, where
        // reserving too much is harmless — behind a drawn panel it is not:
        // measured 2026-10-22, it left 35px of dead backdrop past the longest
        // label. Names are truncated to 14 characters plus an ellipsis and set
        // in the mono face at 11px, so the glyph count is the width.
        const labelW = RESOURCE_ICON_R + 6
            + this.truncateResourceName(item.resource.name).length * LABEL_CHAR_W;
        const labelEdge = item.x + item.dir * labelW;
        pts.push({ x: Math.min(iconEdge, labelEdge), y: item.y - RESOURCE_ICON_R });
        pts.push({ x: Math.max(iconEdge, labelEdge), y: item.y + RESOURCE_ICON_R });
      }
      // Starts right at the network box's own edge, not before — the box
      // and its link into the resource list must stay visible, only the
      // resource area itself needs to occlude what's behind it. Bug report
      // 2026-10-19 (screenshot): using resourceColumnBypassY's own x
      // (netX, the box's CENTER — correct for contentBBox, which only
      // needs the bypass line on screen at all) pulled minX back a full
      // NODE_HALF_W past the edge and hid half the network box under the
      // backdrop. The box edge's own x is the right anchor for both points
      // here — only the bypass line's y (if any) needs including.
      const net = this.visibleNetworks.find((n) => n.site.id === this.expandedSiteId);
      const dir = this.resourceLayout[0].dir;
      const edgeX = net ? net.x + dir * NODE_HALF_W : null;
      // Only the y of these two: their x is the node's edge, and the panel
      // must start beside the node, not on it (see NODE_GAP below).
      if (edgeX !== null) {
        pts.push({ x: edgeX + dir * NODE_GAP, y: net.y });
        if (this.resourceColumnBypassY !== null && this.resourceLayout.some((r) => r.col > 0)) {
          pts.push({ x: edgeX + dir * NODE_GAP, y: this.resourceColumnBypassY });
        }
      }
      const PAD = 8;
      let minX = Math.min(...pts.map((p) => p.x)) - PAD;
      let maxX = Math.max(...pts.map((p) => p.x)) + PAD;
      const minY = Math.min(...pts.map((p) => p.y)) - PAD;
      const maxY = Math.max(...pts.map((p) => p.y)) + PAD;
      // The near edge is a hard bound, not a padded one: PAD pulled it back
      // across the node box's edge, so the panel started 5px *inside* the node
      // (measured 2026-10-22) instead of leaving a gap beside it.
      if (edgeX !== null) {
        if (dir > 0) minX = edgeX + NODE_GAP;
        else maxX = edgeX - NODE_GAP;
      }
      return { x: minX, y: minY, width: maxX - minX, height: maxY - minY };
    },
    // Site-type peers are already represented by their gateway node (ring color
    // shows status) — excluded from every tier below to avoid confusing
    // duplicate dots.
    relevantLivePeers() {
      return this.livePeers.filter((p) => p.type !== "site");
    },
    // edge-hub-radial-topology: one secondary hub node per EdgeHub, fanned
    // on their own outer ring — independent of the gateway/network ring's
    // own angle math (EDGE_HUB_RING sits well past it), so adding edge hubs
    // never reflows the existing gateway/network spoke angles.
    //
    // Fan starts due EAST (0°), not the usual north (-90°, every other ring
    // in this diagram's default): .topo's own box is wide and short (CSS
    // caps height at 440px, width is whatever the card is). A lone edge hub
    // — the common case — placed north pushes contentBBox tall instead of
    // wide; against a wide/short box that forces a much bigger scale-down
    // to fit the height, stranding the whole diagram, now tiny, in a sea of
    // unused horizontal space (bug report 2026-10-19, screenshot). East
    // spends the ring's extra size on the dimension the box actually has
    // slack in.
    edgeHubLayout() {
      const total = this.edgeHubs.length;
      return this.edgeHubs.map((hub, i) => {
        const angle = angleAt(i, total, 0);
        const { x, y } = polar(angle, EDGE_HUB_RING);
        return { hub, angle, x, y };
      });
    },
    edgeHubById() {
      const map = new Map();
      for (const item of this.edgeHubLayout) map.set(item.hub.id, item);
      return map;
    },
    // A peer whose derived edge home is actually rendered here belongs at
    // that edge hub, not at the center — excluded from the central hub's
    // own tiers so it never appears twice (edge-hub-radial-topology
    // acceptance: "unter seinem Edge-Hub, nicht unter dem Zentral-Hub").
    centralLivePeers() {
      return this.relevantLivePeers.filter((p) => !p.edgeHubId || !this.edgeHubById.has(p.edgeHubId));
    },
    // topology-peer-detail-levels: which of the three detail tiers applies,
    // driven by the *uncapped* connected+stale total (peerStatusCounts) —
    // not livePeers.length, which is capped at PEER_TIER2_MAX and would
    // under-report once a hub actually has that many peers. "none" when
    // there's nothing live at all (nothing to draw). Without peerStatusCounts
    // (the portal) livePeers is the complete list and its length decides.
    peerTier() {
      const total = this.peerStatusCounts
        ? (this.peerStatusCounts.connected || 0) + (this.peerStatusCounts.stale || 0)
        : this.relevantLivePeers.length;
      if (total === 0) return "none";
      if (total <= PEER_TIER1_MAX) return "icons";
      if (total <= PEER_TIER2_MAX) return "orbit";
      return "collapsed";
    },
    // Tier 1 ("wenige Peers") and tier 2 ("viele Peers") share this layout —
    // only the dot size/label visibility differ in the template. Tier 2
    // sorts connected-before-stale so the two groups read as two arcs
    // rather than an arbitrary interleave.
    livePeerLayout() {
      if (this.peerTier !== "icons" && this.peerTier !== "orbit") return [];
      let list = this.centralLivePeers;
      if (this.peerTier === "orbit") {
        list = [...list].sort((a, b) => {
          if (a.connectionStatus === b.connectionStatus) return 0;
          return a.connectionStatus === "CONNECTED" ? -1 : 1;
        });
      }
      // peer-orbit-free-arcs: keep off the spokes to first-ring networks and
      // off the hub's own label below it — see freeArcAngles.
      const obstacles = [{ angle: HUB_LABEL_ANGLE, half: HUB_LABEL_CLEARANCE }];
      for (const g of this.gatewayLayout) if (g.isCentral) obstacles.push({ angle: g.angle, half: SPOKE_CLEARANCE });
      for (const n of this.directNetworkLayout) {
        // A partner writes a second label line ("Partner") under its box, so its spoke keeps
        // peers further away (the geometry is checked in scripts/ring-angles.test.mjs).
        if (n.parentX === CX && n.parentY === CY) {
          obstacles.push({ angle: n.angle, half: n.site.kind === "external" ? PARTNER_SPOKE_CLEARANCE : SPOKE_CLEARANCE });
        }
      }
      const icons = this.peerTier === "icons";
      const orbit = icons ? PEER_ICON_ORBIT : LIVE_DOT_ORBIT;
      const angles = freeArcAngles(list.length, obstacles);
      return list.map((p, i) => {
        const angle = angles[i];
        return { peer: p, angle, sub: this.peerSubLabel(p),
                 x: CX + orbit * Math.cos(angle), y: CY + orbit * Math.sin(angle),
                 label: icons ? radialPeerLabel(angle, PEER_ICON_R) : null };
      });
    },
    // edge-hub-radial-topology: per edge hub, the peers that dial it, fanned
    // locally around that hub's own x/y (localPolar) — gated behind the
    // same peerTier as the center so a huge roster collapses everywhere at
    // once rather than showing individual dots at the edges only.
    edgeHubPeerLayout() {
      if (this.peerTier !== "icons" && this.peerTier !== "orbit") return [];
      const out = [];
      for (const item of this.edgeHubLayout) {
        const peers = this.relevantLivePeers.filter((p) => p.edgeHubId === item.hub.id);
        if (peers.length === 0) continue;
        const angles = fanAngles(item.angle, peers.length);
        // Same detail tier as the central hub: with few peers each is an icon with its name and
        // IP (written outward from the edge), with many a dot and a tooltip.
        const icons = this.peerTier === "icons";
        const orbit = icons ? EDGE_HUB_PEER_ICON_ORBIT : EDGE_HUB_PEER_ORBIT;
        peers.forEach((p, i) => {
          const { x, y } = localPolar(item.x, item.y, angles[i], orbit);
          out.push({ peer: p, hub: item.hub, x, y, sub: this.peerSubLabel(p),
                     label: icons ? radialPeerLabel(angles[i], PEER_ICON_R) : null });
        });
      }
      return out;
    },
    // Tier 3 ("eingeklappt") position — a single fixed point rather than
    // something derived from gatewayLayout/visibleNetworks, since there's
    // exactly one of these regardless of how many peers it summarizes.
    peerSummaryLayout() {
      if (this.peerTier !== "collapsed") return null;
      return { x: CX, y: CY + PEER_SUMMARY_DIST };
    },
    // Bounding box of everything actually on screen right now (hub, gateway
    // nodes, network boxes, and — if a network is drilled into — its resource
    // fan), padded, with a floor so a near-empty topology doesn't zoom in
    // absurdly. Replaces a fixed-size pan window that assumed a roughly
    // symmetric spread around the focused node: that assumption broke for
    // off-center sites and for networks with many resources, clipping nodes
    // at the top/edge while leaving the opposite side empty.
    contentBBox() {
      const pts = [
        { x: CX - HUB_R, y: CY - HUB_R },
        { x: CX + HUB_R, y: CY + HUB_R + 30 }, // hub label + endpoint line
      ];
      const addBox = (x, y, labelLines, above = false) => {
        // the label lines sit under the box, or above it (labelAbove)
        pts.push({ x: x - NODE_HALF_W, y: y - NODE_HALF_H - (above ? 14 * labelLines : 0) });
        pts.push({ x: x + NODE_HALF_W, y: y + NODE_HALF_H + (above ? 0 : 14 * labelLines) });
      };
      const addResourceRow = (item) => {
        // The label hangs off the icon in the row's own direction (dir) —
        // pad that side by the approx label width, the icon side by just
        // the icon radius.
        const iconEdge = item.dir > 0 ? item.x - RESOURCE_ICON_R : item.x + RESOURCE_ICON_R;
        const labelEdge = item.dir > 0 ? item.x + RESOURCE_ICON_R + RESOURCE_LABEL_W
                                        : item.x - RESOURCE_ICON_R - RESOURCE_LABEL_W;
        pts.push({ x: Math.min(iconEdge, labelEdge), y: item.y - RESOURCE_ICON_R });
        pts.push({ x: Math.max(iconEdge, labelEdge), y: item.y + RESOURCE_ICON_R });
      };
      for (const item of this.gatewayLayout) addBox(item.x, item.y, item.gateway.sites.length > 1 ? 2 : 1, this.labelAbove(item));
      for (const item of this.visibleNetworks) addBox(item.x, item.y, item.expanded || this.isPartner(item.site) ? 2 : 1, this.labelAbove(item));
      for (const item of this.resourceLayout) addResourceRow(item);
      // The column-2+ bypass line (resourceBranchPath) runs a row-height
      // above the topmost row — pad for it explicitly, or a multi-column
      // site clips its own connecting line at the top of the viewBox.
      if (this.resourceColumnBypassY !== null && this.resourceLayout.some((r) => r.col > 0)) {
        pts.push({ x: this.resourceLayout[0].netX, y: this.resourceColumnBypassY });
      }
      // Tier 2 ("orbit") is a small dot with no permanent label (hover only); tier 1 ("icons")
      // carries a name and an IP — peerExtent pads for whichever applies.
      for (const d of this.livePeerLayout) pts.push(...peerExtent(d));
      if (this.peerSummaryLayout) {
        const s = this.peerSummaryLayout;
        pts.push({ x: s.x - NODE_HALF_W, y: s.y - NODE_HALF_H });
        pts.push({ x: s.x + NODE_HALF_W, y: s.y + NODE_HALF_H + 14 });
      }
      // edge-hub-radial-topology: edge hub nodes (ring + two label lines)
      // and their own local peer fan need the same bbox treatment as every
      // other node, or panning/viewBox sizing would clip them.
      for (const item of this.edgeHubLayout) {
        pts.push({ x: item.x - EDGE_HUB_R, y: item.y - EDGE_HUB_R });
        pts.push({ x: item.x + EDGE_HUB_R, y: item.y + EDGE_HUB_R + 30 });
      }
      for (const d of this.edgeHubPeerLayout) pts.push(...peerExtent(d));

      const PAD = CONTENT_PAD;
      let minX = Math.min(...pts.map((p) => p.x)) - PAD;
      let maxX = Math.max(...pts.map((p) => p.x)) + PAD;
      let minY = Math.min(...pts.map((p) => p.y)) - PAD;
      let maxY = Math.max(...pts.map((p) => p.y)) + PAD;

      const MIN_W = 480, MIN_H = 320;
      let w = maxX - minX, h = maxY - minY;
      if (w < MIN_W) { const d = (MIN_W - w) / 2; minX -= d; maxX += d; w = MIN_W; }
      if (h < MIN_H) { const d = (MIN_H - h) / 2; minY -= d; maxY += d; h = MIN_H; }

      return { x: minX, y: minY, w, h };
    },
    // The window at zoom 1: the content bbox, capped at MAX_VIEW_W/H so a
    // large diagram stays readable instead of shrinking to specks.
    baseView() {
      const b = this.contentBBox;
      return { w: Math.min(b.w, MAX_VIEW_W), h: Math.min(b.h, MAX_VIEW_H) };
    },
    // The zoom at which the whole content fits — 1 when it fits the cap
    // already. Reset goes here, and zooming out stops here.
    fitZoom() {
      const b = this.contentBBox, v = this.baseView;
      return Math.min(1, v.w / b.w, v.h / b.h);
    },
    // The stored zoom, kept inside what the current content allows — the
    // content changes under it whenever a network opens or closes.
    effectiveZoom() {
      return Math.min(MAX_ZOOM, Math.max(this.fitZoom, this.zoom));
    },
    canZoomIn() { return this.effectiveZoom < MAX_ZOOM - 1e-6; },
    canZoomOut() { return this.effectiveZoom > this.fitZoom + 1e-6; },
    // Something lies outside the window. Mouse drag works regardless (within
    // PAN_SLACK); touch only takes over the gesture when there is something
    // to reveal, so swiping across a diagram that fits still scrolls the page.
    needsPan() {
      const b = this.contentBBox, r = this.viewBoxRect;
      return b.w > r.w + 1 || b.h > r.h + 1;
    },
    // Visible window: the base window divided by the zoom, recentered by the
    // current pan offset and clamped so dragging can't wander into empty
    // space far past the content's own edges (PAN_SLACK allows a little).
    viewBoxRect() {
      const b = this.contentBBox;
      const w = this.baseView.w / this.effectiveZoom;
      const h = this.baseView.h / this.effectiveZoom;
      const rangeX = Math.max(0, (b.w - w) / 2) + PAN_SLACK;
      const rangeY = Math.max(0, (b.h - h) / 2) + PAN_SLACK;
      const panX = Math.min(Math.max(this.panX, -rangeX), rangeX);
      const panY = Math.min(Math.max(this.panY, -rangeY), rangeY);
      const x = b.x + b.w / 2 - w / 2 + panX;
      const y = b.y + b.h / 2 - h / 2 + panY;
      return { x, y, w, h };
    },
    viewBox() {
      const b = this.viewBoxRect;
      return `${b.x} ${b.y} ${b.w} ${b.h}`;
    },
  },
  methods: {
    t(key, vars) { return t(key, vars); },
    linkPath(x1, y1, x2, y2, bow) { return curvePath(x1, y1, x2, y2, bow); },
    isPartner(site) { return !!site && site.kind === "external"; },
    // A box above the node it hangs from has its link arriving at the bottom edge, straight through
    // the label written under it. Those labels go above the box instead; every other box keeps its
    // label below. (Gateways carry centerX/Y, networks parentX/Y.)
    labelAbove(item) {
      const py = item.parentY !== undefined ? item.parentY : item.centerY;
      return py !== undefined && item.y < py - NODE_HALF_H * 2;
    },
    // Baseline of a box's n-th label line (0 = name): under the box, or above it for labelAbove.
    labelY(item, line, below = NODE_HALF_H + 15 + line * 13) {
      return this.labelAbove(item) ? -(NODE_HALF_H + 8 + line * 13) : below;
    },
    togglePartners() {
      this.showPartners = !this.showPartners;
      saveShowPartners(this.showPartners);
    },
    // Hub → partner: stops at the box edge so the arrowhead is visible instead
    // of ending under the box.
    partnerLinkPath(item) {
      const dx = item.x - item.parentX, dy = item.y - item.parentY;
      const len = Math.hypot(dx, dy) || 1;
      const ux = dx / len, uy = dy / len;
      const exit = Math.min(NODE_HALF_W / (Math.abs(ux) || 1e-6), NODE_HALF_H / (Math.abs(uy) || 1e-6)) + 3;
      return curvePath(item.parentX, item.parentY, item.x - ux * exit, item.y - uy * exit);
    },
    // Shared by gatewayGroups (central) and edgeHubGatewayLayout (per edge
    // hub) — same "sites sharing a gatewayPeerId collapse into one spoke"
    // rule, just over whichever site list the caller already scoped.
    groupSitesByGateway(list) {
      const map = new Map();
      for (const s of list) {
        if (!s.gatewayPeerId) continue;
        if (!map.has(s.gatewayPeerId)) {
          map.set(s.gatewayPeerId, {
            gatewayPeerId: s.gatewayPeerId,
            gatewayPeerName: s.gatewayPeerName,
            gatewayOnline: s.gatewayOnline,
            gatewayIp: s.gatewayIp,
            gatewayLastSeenAt: s.gatewayLastSeenAt,
            sites: [],
          });
        }
        map.get(s.gatewayPeerId).sites.push(s);
      }
      return Array.from(map.values());
    },
    // A column-0 resource row sits directly left of column 1's icons at the
    // same y for some rows (resourceLayout's startY math), so an untruncated
    // long name runs underneath the next column's row and its icon.
    truncateResourceName(name) {
      return name.length > 14 ? name.slice(0, 14) + "…" : name;
    },
    // topology-resource-ring: a closed circle, not the previous ~160° open
    // arc (which read as a loading spinner) — so this just needs the branch
    // line's endpoint now, not an SVG path. See resourceBranchPath for that
    // line itself.
    //
    // One rounded-corner path per resource row: network box → spine-entry
    // corner → this row's corner → the ring's outer edge (not the icon's
    // center — the line must end at the ring, not run on underneath it).
    // Every row's path shares its first two points with every other row's
    // (identical geometry, renders as one overlapping line) — this replaces
    // the old trio of independent trunk/spine/branch <line> elements, which
    // only *looked* cornered where two unrelated lines happened to cross; an
    // actually rounded join needs one continuous path instead. A lone
    // resource in its column needs no spine at all — net box and icon
    // already sit on the same y (see resourceLayout's startY math), and
    // roundedOrthogonalPath already degenerates a coincident-point corner to
    // a straight line, so no special case is needed here either.
    // topology-expanded-site-columns: spineX is per-row now (one spine per
    // column, item.col/item.spineX set in resourceLayout) instead of a
    // single diagram-wide resourceSpineX.
    //
    // Column 0 connects directly, same as the single-column case always did
    // — its spine sits between the network box and its own icons, so a
    // straight horizontal entry at netY never crosses anything.
    //
    // Column 1+ does NOT cut straight across at netY to its own (much
    // further out) spine — that line would run at the same y as every
    // row in column 0, slicing straight through whichever one happens to
    // sit near netY (bug report 2026-10-03, screenshot: the line to column
    // 2 ran directly through "adguard" in column 1). Instead it enters via
    // column 0's spine, detours to a bypass y clear of every column's rows
    // (above the whole fan), travels across at that safe height, then drops
    // down to its own spine and row.
    resourceBranchPath(item) {
      const iconEdgeX = item.dir > 0 ? item.x - RESOURCE_ICON_R : item.x + RESOURCE_ICON_R;
      const spine0X = item.netX + item.dir * (NODE_HALF_W + RESOURCE_SPINE_GAP);
      if (item.col === 0) {
        const points = [
          { x: item.netX, y: item.netY },
          { x: spine0X, y: item.netY },
          { x: spine0X, y: item.y },
          { x: iconEdgeX, y: item.y },
        ];
        return roundedOrthogonalPath(points, RESOURCE_TREE_CORNER_R);
      }
      const bypassY = this.resourceColumnBypassY;
      const points = [
        { x: item.netX, y: item.netY },
        { x: spine0X, y: item.netY },
        { x: spine0X, y: bypassY },
        { x: item.spineX, y: bypassY },
        { x: item.spineX, y: item.y },
        { x: iconEdgeX, y: item.y },
      ];
      return roundedOrthogonalPath(points, RESOURCE_TREE_CORNER_R);
    },
    // topology-resource-ring: "Mein Zugang" wording for the same tri-state
    // (myaccess-reachability-indicator) — null/true/false here map to
    // "unknown" (no gateway at this site at all)/"live"/"down".
    resourceReachability(item) {
      if (item.gatewayOnline === true) return "live";
      if (item.gatewayOnline === false) return "down";
      return "unknown";
    },
    // Drag-to-pan, mouse and touch alike via Pointer Events. Always on for a
    // mouse — nothing says a diagram can be dragged, so it must not depend on
    // its size; on touch only when there is something to pan to (needsPan).
    onPointerDown(e) {
      if (e.pointerType === "touch" && !this.needsPan) return;
      // Don't commit to a drag (and don't capture the pointer) yet — a plain
      // click on a node must survive. Per the Pointer Events spec, once an
      // element captures the pointer, the pointerup/click for that pointer
      // gets redirected to the capturing element instead of the node under
      // the cursor, which silently ate clicks on network/gateway/resource
      // nodes whenever the diagram was big enough to need panning. Capture
      // is deferred to onPointerMove, once real movement crosses a small
      // threshold — that's what actually distinguishes a pan from a click.
      this.dragStartPointer = { x: e.clientX, y: e.clientY };
      this.dragStartPan = { x: this.panX, y: this.panY };
      this._pendingPointerId = e.pointerId;
      this._pendingTarget = e.currentTarget;
    },
    onPointerMove(e) {
      if (!this.dragStartPointer) return;
      if (!this.dragging) {
        const moved = Math.hypot(e.clientX - this.dragStartPointer.x, e.clientY - this.dragStartPointer.y);
        if (moved < DRAG_THRESHOLD_PX) return;
        this.dragging = true;
        this._pendingTarget.setPointerCapture(this._pendingPointerId);
      }
      const rect = e.currentTarget.getBoundingClientRect();
      const b = this.viewBoxRect;
      const scale = Math.min(rect.width / b.w, rect.height / b.h);
      if (!scale) return;
      // Content follows the cursor: dragging right reveals what was to the
      // left, so the viewBox itself moves the opposite way.
      const dxUser = (e.clientX - this.dragStartPointer.x) / scale;
      const dyUser = (e.clientY - this.dragStartPointer.y) / scale;
      this.panX = this.dragStartPan.x - dxUser;
      this.panY = this.dragStartPan.y - dyUser;
    },
    onPointerUp(e) {
      if (this.dragging) {
        try { e.currentTarget.releasePointerCapture(e.pointerId); } catch { /* already released */ }
      }
      this.dragging = false;
      this.dragStartPointer = null;
      this.dragStartPan = null;
      this._pendingPointerId = null;
      this._pendingTarget = null;
    },
    resetPan() { this.panX = 0; this.panY = 0; },
    // Zoom about the window's centre: the centre is contentBBox's centre plus
    // the pan offset, which a zoom change leaves alone.
    zoomIn() { this.zoom = Math.min(MAX_ZOOM, this.effectiveZoom * BUTTON_ZOOM_STEP); },
    zoomOut() { this.zoom = Math.max(this.fitZoom, this.effectiveZoom / BUTTON_ZOOM_STEP); },
    // Reset shows everything, even when that is more than the readable cap —
    // smaller beats cut off.
    resetView() { this.zoom = this.fitZoom; this.resetPan(); },
    onKeyDown(evt) {
      const k = zoomKey(evt);
      if (!k) return;
      evt.preventDefault();
      if (k === "in") this.zoomIn();
      else if (k === "out") this.zoomOut();
      else this.resetView();
    },
    // No active type filter → the backend's per-site count (site.resourceCount)
    // is the true, uncapped total (a plain GROUP BY over every resource) and is
    // what the Networks table shows too. A type filter narrows what should be
    // counted, and there's no backend-supplied filtered-per-site count to use
    // instead, so that case falls back to counting the (capped) resources array.
    countForSite(site) {
      if (this.activeTypes.size === 0) return site.resourceCount || 0;
      return this.filteredResourceCount.get(site.id) || 0;
    },
    partnerIconMarkup() {
      return (ICON_PATHS["external-link"] || []).join("");
    },
    networkIconMarkup() {
      return (ICON_PATHS.networks || []).join("");
    },
    routerIconMarkup() {
      return (ICON_PATHS.router || []).join("");
    },
    resourceIconMarkup(type) {
      const paths = ICON_PATHS[type || "computer"] || ICON_PATHS.computer;
      return paths.join("");
    },
    // topology-peer-detail-levels, tier 1: device-category icon per peer,
    // same fallback convention as the admin heatmap's peerIconName — an
    // unset/"other" device falls back to the generic "peers" glyph rather
    // than a made-up default.
    peerDeviceIconMarkup(deviceType) {
      const key = deviceType && deviceType !== "other" ? deviceType : "peers";
      const paths = ICON_PATHS[key] || ICON_PATHS.peers;
      return paths.join("");
    },
    // "live" | "stale" — the CSS class suffix for a peer node/dot's ring.
    // Never "disconnected": that status is never shipped in livePeers at
    // all (Variante B), so this function's callers never see it. Defaults
    // to "live" rather than branching on an exact "CONNECTED" match — the
    // liveMode polling overlay (/api/v1/peers/live) has no connectionStatus
    // field at all, and every peer it returns handshook within the last 3
    // minutes anyway, so "not explicitly stale" is the correct read there.
    peerStatusClass(peer) {
      return peer.connectionStatus === "STALE" || peer.connectionStatus === "DISCONNECTED" ? "stale" : "live";
    },
    // The portal also lists devices without a tunnel, so a device's line there reads like a gateway's.
    peerLinkClass(peer) {
      if (this.portal) return ["link", peer.connectionStatus === "CONNECTED" ? "" : "link-down"];
      return ["link-live", peer.trafficTier === "flowing" ? "link-flowing" : "",
              peer.trafficTier === "flowing-heavy" ? "link-flowing-heavy" : ""];
    },
    // The line under a device's name: its address for the admin, for its owner whether it is connected.
    peerSubLabel(peer) {
      return this.portal ? this.portalPeerState(peer) : peer.assignedIp || peer.assignedIpv6;
    },
    portalPeerState(peer) {
      return t(peer.connectionStatus === "CONNECTED" ? "topology.portal_connected" : "topology.portal_disconnected");
    },
    peerTooltipDetail(peer) {
      if (this.portal) {
        if (!peer.lastSeenAt) return t("topology.portal_never_connected");
        if (peer.connectionStatus === "CONNECTED") return this.portalPeerState(peer);
        return `${this.portalPeerState(peer)} · ${t("topology.portal_last_connected", { when: relativeTime(peer.lastSeenAt) })}`;
      }
      const status = peer.connectionStatus === "CONNECTED"
          ? t("topology.peer_status_connected") : t("topology.peer_status_stale");
      return `${status} · ${relativeTime(peer.lastSeenAt)}`;
    },
    showPeerTooltip(event, peer) {
      const rect = this.$el.getBoundingClientRect();
      this.peerTooltip = { peer, x: event.clientX - rect.left + 14, y: event.clientY - rect.top - 10 };
    },
    movePeerTooltip(event) {
      if (!this.peerTooltip) return;
      const rect = this.$el.getBoundingClientRect();
      this.peerTooltip = { ...this.peerTooltip, x: event.clientX - rect.left + 14, y: event.clientY - rect.top - 10 };
    },
    hidePeerTooltip() { this.peerTooltip = null; },
    // Tier 3's distribution bar: width in px of one segment of a 64px-wide
    // bar, proportional to that status's share of the total. Disconnected
    // isn't drawn at all — the bar visualizes "what's reachable right now"
    // (connected/stale), not the full roster; the numbers above it already
    // carry the disconnected count.
    peerSummaryBarSegment(key) {
      const c = this.peerStatusCounts;
      if (!c) return 0;
      const total = c.connected + c.stale + c.disconnected;
      if (total === 0) return 0;
      return Math.round((c[key] / total) * 64);
    },
    onGatewayClick(gatewayPeerId) {
      // Switching gateways (or collapsing one) always invalidates whichever
      // network was expanded — its box may no longer be on screen. The
      // viewBox itself re-fits reactively (contentBBox); only the manual
      // pan offset needs clearing so a drag from the old view doesn't leak
      // into the new one.
      this.expandedSiteId = null;
      this.resetPan();
      this.expandedGatewayId = this.expandedGatewayId === gatewayPeerId ? null : gatewayPeerId;
    },
    /**
     * topology-center-on-expand: put the window over what was just opened.
     *
     * The viewBox is capped (MAX_VIEW_W/H) and centred on the whole content
     * bbox. Expanding a network grows that bbox on one side, so the thing the
     * operator just clicked slides toward the edge and off it — the diagram
     * looked cut off exactly when it had the most to show. Panning is possible
     * but nothing says so, and nobody drags a diagram they believe is broken.
     *
     * Runs after the layout recomputes, because the rows it measures do not
     * exist until expandedSiteId is set. The clamp in viewBoxRect still
     * applies, so this can never pan into empty space.
     *
     * topology-zoom-pan: the opened list has to fit completely, so the zoom
     * drops as far as needed (never below fitZoom). It never rises here — an
     * operator who zoomed out keeps the overview.
     */
    centerOnExpandedNetwork() {
      this.$nextTick(() => {
        const net = this.visibleNetworks.find((n) => n.expanded);
        if (!net) return;
        const pts = [
          { x: net.x - NODE_HALF_W, y: net.y - NODE_HALF_H },
          { x: net.x + NODE_HALF_W, y: net.y + NODE_HALF_H },
        ];
        for (const r of this.resourceLayout) {
          const labelEdge = r.dir > 0 ? r.x + RESOURCE_ICON_R + RESOURCE_LABEL_W
                                       : r.x - RESOURCE_ICON_R - RESOURCE_LABEL_W;
          pts.push({ x: Math.min(r.x, labelEdge), y: r.y - RESOURCE_ICON_R });
          pts.push({ x: Math.max(r.x, labelEdge), y: r.y + RESOURCE_ICON_R });
        }
        const minX = Math.min(...pts.map((p) => p.x)), maxX = Math.max(...pts.map((p) => p.x));
        const minY = Math.min(...pts.map((p) => p.y)), maxY = Math.max(...pts.map((p) => p.y));
        const cx = (minX + maxX) / 2;
        const cy = (minY + maxY) / 2;
        const needW = maxX - minX + 2 * CONTENT_PAD, needH = maxY - minY + 2 * CONTENT_PAD;
        const fits = Math.min(this.baseView.w / needW, this.baseView.h / needH);
        this.zoom = Math.max(this.fitZoom, Math.min(this.effectiveZoom, fits));
        const b = this.contentBBox;
        this.panX = cx - (b.x + b.w / 2);
        this.panY = cy - (b.y + b.h / 2);
      });
    },
    onNetworkClick(site) {
      // Closing keeps the window where it is — jumping back would throw away
      // the place the operator was looking at. The clamp pulls it in if the
      // content shrank past it.
      if (this.expandedSiteId === site.id) {
        this.expandedSiteId = null;
        return;
      }
      this.resetPan();
      // A gateway group left open while an unrelated site drills into its
      // resource columns clutters the diagram and can visually collide with
      // it (bug report 2026-10-03: a resource-column connecting line ran
      // across an unrelated, still-expanded gateway node). Only clear it
      // when the newly expanded site isn't itself one of that gateway's own
      // members — collapsing the gateway in that case would remove the very
      // network box the user just clicked.
      if (this.expandedGatewayId && site.gatewayPeerId !== this.expandedGatewayId) {
        this.expandedGatewayId = null;
      }
      this.expandedSiteId = site.id;
      this.maybeLoadSiteResources(site);
      this.centerOnExpandedNetwork();
    },
    // The diagram-wide payload caps resources at TOPOLOGY_RESOURCE_CAP; a
    // network whose resources didn't make that cap would otherwise fan out
    // into nothing when drilled into. Fetch its real, uncapped list once.
    async maybeLoadSiteResources(site) {
      if (this.siteResourceCache[site.id]) return;
      const cappedCount = this.resources.filter((r) => r.siteId === site.id).length;
      if (cappedCount >= site.resourceCount) return;
      this.siteResourceLoading = site.id;
      try {
        const res = await fetch(`/api/v1/dashboard/topology/site-resources/${site.id}`);
        if (res.ok) {
          const data = await res.json();
          this.siteResourceCache = { ...this.siteResourceCache, [site.id]: data };
          // The rows this site actually has arrive here, not at click time —
          // centring on the partial layout would leave the full one off to
          // one side again, which is the bug this is part of fixing.
          this.centerOnExpandedNetwork();
        }
      } catch (e) {
        // Silent — the "hidden due to display limit" fallback in the template
        // still covers this site if the fetch fails.
      } finally {
        if (this.siteResourceLoading === site.id) this.siteResourceLoading = null;
      }
    },
    onResourceClick(siteId, resourceId) {
      this.$emit("resource", { siteId, resourceId });
    },
    toggleType(key) {
      const next = new Set(this.activeTypes);
      if (next.has(key)) next.delete(key); else next.add(key);
      this.activeTypes = next;
    },
    clearTypes() { this.activeTypes = new Set(); },
    isExternalResource(resource) {
      const site = this.sites.find((s) => s.id === resource.siteId);
      return !!site && site.kind === "external";
    },
    showTooltip(event, resource, reachability) {
      const rect = this.$el.getBoundingClientRect();
      this.tooltip = { resource, reachability, x: event.clientX - rect.left + 14, y: event.clientY - rect.top - 10 };
    },
    moveTooltip(event) {
      if (!this.tooltip) return;
      const rect = this.$el.getBoundingClientRect();
      this.tooltip = { ...this.tooltip, x: event.clientX - rect.left + 14, y: event.clientY - rect.top - 10 };
    },
    hideTooltip() { this.tooltip = null; },
    showNetworkTooltip(event, site) {
      const rect = this.$el.getBoundingClientRect();
      this.networkTooltip = { site, x: event.clientX - rect.left + 14, y: event.clientY - rect.top - 10 };
    },
    moveNetworkTooltip(event) {
      if (!this.networkTooltip) return;
      const rect = this.$el.getBoundingClientRect();
      this.networkTooltip = { ...this.networkTooltip, x: event.clientX - rect.left + 14, y: event.clientY - rect.top - 10 };
    },
    hideNetworkTooltip() { this.networkTooltip = null; },
    showGatewayTooltip(event, gateway) {
      const rect = this.$el.getBoundingClientRect();
      this.gatewayTooltip = { gateway, x: event.clientX - rect.left + 14, y: event.clientY - rect.top - 10 };
    },
    moveGatewayTooltip(event) {
      if (!this.gatewayTooltip) return;
      const rect = this.$el.getBoundingClientRect();
      this.gatewayTooltip = { ...this.gatewayTooltip, x: event.clientX - rect.left + 14, y: event.clientY - rect.top - 10 };
    },
    hideGatewayTooltip() { this.gatewayTooltip = null; },
    showEdgeHubTooltip(event, hub) {
      const rect = this.$el.getBoundingClientRect();
      this.edgeHubTooltip = { hub, x: event.clientX - rect.left + 14, y: event.clientY - rect.top - 10 };
    },
    moveEdgeHubTooltip(event) {
      if (!this.edgeHubTooltip) return;
      const rect = this.$el.getBoundingClientRect();
      this.edgeHubTooltip = { ...this.edgeHubTooltip, x: event.clientX - rect.left + 14, y: event.clientY - rect.top - 10 };
    },
    hideEdgeHubTooltip() { this.edgeHubTooltip = null; },
    // edge-online-status: an enabled edge is "online" only while it keeps reporting. The
    // portal passes no reportState (null) and keeps the plain enabled/disabled wording.
    edgeHubStateText(hub) {
      if (!hub.enabled) return t("topology.edge_hub_disabled");
      if (hub.reportState === "STALE") return t("edge_hubs.state_stale");
      if (hub.reportState === "NEVER") return t("edge_hubs.sync_never");
      if (hub.reportState === "ONLINE") return t("edge_hubs.state_online");
      return t("topology.edge_hub_enabled");
    },
    edgeHubRingStyle(hub) {
      if (!hub.enabled || hub.reportState === "NEVER") return "stroke: var(--fg3); stroke-width:2";
      if (hub.reportState === "STALE") return "stroke: var(--warning-fg); stroke-width:2.5; stroke-dasharray: 5 4";
      return "stroke: var(--success-fg); stroke-width:2.5";
    },
    gatewayRingStyle(item) {
      if (item.expanded) return "stroke: var(--accent); stroke-width: 3";
      return item.gateway.gatewayOnline
        ? "stroke: var(--success-fg); stroke-width: 2.5"
        : "stroke: var(--fg3); stroke-width: 2";
    },
    networkRingStyle(item) {
      return item.expanded ? "stroke: var(--accent); stroke-width: 3" : "";
    },
    // Bug report 2026-10-03: a resource column's connecting line could cross
    // an unrelated, still-expanded gateway node — fixed primarily by onNetworkClick
    // collapsing an unrelated gateway and by drawing the resource tree after
    // every other node (see the template's own comment near that block), but
    // dimming every node that isn't part of the active drilldown also makes
    // it the clear visual focus instead of just technically on top. `fallback`
    // keeps each node's own pre-existing opacity rule (e.g. an empty network
    // box) for when nothing is expanded at all.
    nodeFocusStyle(isRelevant, fallback) {
      if (this.expandedSiteId && !isRelevant) return "opacity: 0.35";
      return fallback || "";
    },
    // edge-hub-radial-topology: the edge hub node itself (and its own peer
    // fan) never went through nodeFocusStyle — bug report 2026-10-19,
    // screenshot: a drilled-into central network's resource column visually
    // collided with a full-opacity edge hub sitting right next to it. A hub
    // is "relevant" to the current drilldown when the expanded site is one
    // of its own (sites already carry edgeHubId directly, no need to walk
    // the derived gateway/direct-network layouts to find out).
    edgeHubIsRelevant(hubId) {
      if (!this.expandedSiteId) return true;
      const site = this.sites.find((s) => s.id === this.expandedSiteId);
      return !!site && site.edgeHubId === hubId;
    },
    relativeTime(iso) { return relativeTime(iso); },
    resourceTitle(r) {
      const ports = r.portLabels?.length > 0 ? r.portLabels.join(", ") : t("topology.no_ports");
      return `${r.name} · ${r.ip} · ${ports}`;
    },
  },
  template: `
    <div style="position: relative">
      <!-- Type filter chips -->
      <div v-if="presentTypes.length > 1 || hasPartners"
           style="display: flex; flex-wrap: wrap; gap: var(--space-2); margin-bottom: var(--space-3); font-family: var(--font-sans)">
        <button v-if="hasPartners" @click="togglePartners" :aria-pressed="showPartners"
          :class="['btn','btn-sm', showPartners ? 'btn-secondary' : 'btn-ghost']"
          style="font-size: var(--text-xs); text-transform: none; letter-spacing: 0; height: 24px; padding: 0 10px; display: inline-flex; align-items: center; gap: 5px">
          <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor"
               stroke-width="2" stroke-linecap="round" stroke-linejoin="round"
               style="flex-shrink: 0; opacity: 0.75" v-html="partnerIconMarkup()" />
          {{ t('topology.filter_partners') }}
        </button>
        <button v-if="presentTypes.length > 1" @click="clearTypes"
          :class="['btn','btn-sm', activeTypes.size === 0 ? 'btn-secondary' : 'btn-ghost']"
          style="font-size: var(--text-xs); text-transform: none; letter-spacing: 0; height: 24px; padding: 0 10px; display: inline-flex; align-items: center; gap: 5px">
          {{ t('topology.filter_all') }}
          <span style="font-family: var(--font-mono); opacity: 0.6">{{ resources.length }}</span>
        </button>
        <button v-for="tp in (presentTypes.length > 1 ? presentTypes : [])" :key="tp.key"
          @click="toggleType(tp.key)"
          :class="['btn','btn-sm', activeTypes.has(tp.key) ? 'btn-secondary' : 'btn-ghost']"
          style="font-size: var(--text-xs); text-transform: none; letter-spacing: 0; height: 24px; padding: 0 10px; display: inline-flex; align-items: center; gap: 5px">
          <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor"
               stroke-width="2" stroke-linecap="round" stroke-linejoin="round"
               style="flex-shrink: 0; opacity: 0.75" v-html="resourceIconMarkup(tp.key)" />
          {{ t(tp.labelKey) }}
          <span style="font-family: var(--font-mono); opacity: 0.6">{{ typeCounts.get(tp.key) || 0 }}</span>
        </button>
      </div>

      <div v-if="resourceOverflow > 0" class="muted"
           style="font-size: var(--text-xs); margin-bottom: var(--space-2)">
        {{ t('topology.resource_overflow', { count: resourceOverflow }) }}
      </div>
      <div v-if="sites.length > 0" class="muted" style="font-size: var(--text-xs); margin-bottom: var(--space-2)">{{ t('topology.pan_zoom_hint') }}</div>

      <!-- topology-zoom-pan: same controls as the Atlas, bottom right. -->
      <div v-if="sites.length > 0" style="position: absolute; right: 10px; bottom: 10px; display: flex; flex-direction: column; gap: 2px; z-index: 2">
        <button type="button" class="btn btn-ghost btn-sm" :disabled="!canZoomIn" @click="zoomIn"
                :title="t('atlas.zoom_in')" :aria-label="t('atlas.zoom_in')" style="width: 28px; height: 28px; padding: 0; font-size: var(--text-md)">+</button>
        <button type="button" class="btn btn-ghost btn-sm" :disabled="!canZoomOut" @click="zoomOut"
                :title="t('atlas.zoom_out')" :aria-label="t('atlas.zoom_out')" style="width: 28px; height: 28px; padding: 0; font-size: var(--text-md)">−</button>
        <button type="button" class="btn btn-ghost btn-sm" @click="resetView"
                :title="t('atlas.zoom_reset')" :aria-label="t('atlas.zoom_reset')" style="width: 28px; height: 28px; padding: 0; font-size: 10px">⟲</button>
      </div>

      <!-- Anchored to the bottom of the .topo SVG's own box (not the whole
           card) and below the hub, rather than centered over the whole
           area — centering it there put the hint text directly on top of
           the hub circle/label when there's nothing else on the diagram to
           push it aside. The hub sits at the vertical center of this same
           box (see CX/CY), so bottom-anchoring always clears it. -->
      <div v-if="sites.length === 0" class="topo-empty"
           style="position: absolute; left: 0; right: 0; top: 0; height: min(440px, 55vh); display: flex; align-items: flex-end; justify-content: center; padding-bottom: 20px; pointer-events: none; z-index: 1">
        <span style="pointer-events: auto; text-align: center; max-width: 480px">{{ t('topology.empty_a') }}<router-link to="/networks" style="font-weight: 600; color: var(--fg1); text-decoration: underline">{{ t('nav.networks') }}</router-link>{{ t('topology.empty_b') }}</span>
      </div>

      <svg class="topo" :viewBox="viewBox"
           :style="{
             transition: dragging ? 'none' : 'viewBox 0.3s ease',
             cursor: dragging ? 'grabbing' : 'grab',
             touchAction: needsPan ? 'none' : 'auto',
             userSelect: 'none',
           }"
           @pointerdown="onPointerDown"
           @pointermove="onPointerMove"
           @pointerup="onPointerUp"
           @pointercancel="onPointerUp"
           role="img" aria-label="Netzwerk-Topologie">
        <defs>
          <marker id="partner-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7"
                  markerUnits="userSpaceOnUse" orient="auto">
            <path class="partner-arrow-head" d="M0,1 L9,5 L0,9 z" />
          </marker>
        </defs>

        <!-- Hub-to-gateway / hub-to-direct-network links, swept into a gentle
             mindmap-style curve rather than a ruler-straight radius. -->
        <path v-for="item in gatewayLayout" :key="'gl-'+item.gateway.gatewayPeerId"
              :class="['link', item.gateway.gatewayOnline ? '' : 'link-down']"
              :style="nodeFocusStyle(item.gateway.gatewayPeerId === expandedGatewayId)"
              :d="linkPath(item.centerX, item.centerY, item.x, item.y)" />
        <path v-for="item in directNetworkLayout" :key="'dl-'+item.site.id"
              :class="['link', isPartner(item.site) ? 'link-partner' : '']"
              :style="nodeFocusStyle(item.site.id === expandedSiteId)"
              :marker-end="isPartner(item.site) ? 'url(#partner-arrow)' : null"
              :d="isPartner(item.site) ? partnerLinkPath(item) : linkPath(item.parentX, item.parentY, item.x, item.y)" />

        <!-- Gateway-to-network links (expanded gateway only) -->
        <path v-for="item in expandedGatewayNetworkLayout" :key="'gnl-'+item.site.id"
              class="link"
              :style="nodeFocusStyle(item.site.id === expandedSiteId, 'opacity:0.45')"
              :d="linkPath(item.parentX, item.parentY, item.x, item.y)" />

        <!-- edge-hub-radial-topology: hub-to-edge-hub links, drawn before the
             central hub circle so the hub paints on top where they meet. -->
        <path v-for="item in edgeHubLayout" :key="'ehl-'+item.hub.id"
              class="link"
              :style="nodeFocusStyle(edgeHubIsRelevant(item.hub.id), 'opacity:0.6')"
              :d="linkPath(CX, CY, item.x, item.y)" />

        <!-- Hub -->
        <circle class="hub-pulse" :cx="CX" :cy="CY" :r="HUB_R" />
        <circle class="hub-core"  :cx="CX" :cy="CY" :r="HUB_R - 6" />

        <!-- Brand mark (constellation), knocked out in --fg-on-accent so it
             reads on the accent-filled hub circle in both themes — same mark
             as favicon.svg/islandr-mark.svg, flattened and scaled to fit the
             hub-core radius. Purely decorative: no title/pointer-events, the
             hub-core circle underneath still carries any future interaction. -->
        <g class="hub-mark" :transform="'translate('+(CX-22.68)+','+(CY-22.68)+') scale(0.36)'" style="pointer-events:none">
          <path d="M27 102 L53 90 L71 64 L99 46 M71 64 L65 33" fill="none" stroke-width="3.4" stroke-linecap="round" stroke-linejoin="round" />
          <circle cx="27" cy="102" r="5" />
          <circle cx="53" cy="90" r="4.5" />
          <circle cx="71" cy="64" r="6" />
          <circle cx="99" cy="46" r="5" />
          <circle cx="65" cy="33" r="9" />
        </g>

        <text   class="hub-label" :x="CX" :y="CY + HUB_R + 16">{{ hubLabel || 'Hub' }}</text>
        <text v-if="endpoint" class="hub-endpoint" :x="CX" :y="CY + HUB_R + 30">{{ endpoint }}</text>

        <!-- topology-peer-detail-levels: live-peer links, drawn for tier 1
             ("icons") and tier 2 ("orbit") alike — these come and go with
             recent handshake activity, so the link is thin/dashed-feeling
             (link-live) unlike the static topology below. -->
        <path v-for="d in livePeerLayout" :key="'ll-'+d.peer.id"
              :class="peerLinkClass(d.peer)"
              :d="linkPath(CX, CY, d.x, d.y, 0.1)" />

        <!-- Tier 1 ("wenige Peers", ≤8): a real device icon + status ring,
             same visual language as a resource row — name + IP always
             shown, plus the same rich hover tooltip as tier 2 for the detail
             neither label shows (status, roadwarrior, DNS name). -->
        <template v-if="peerTier === 'icons'">
          <g v-for="d in livePeerLayout" :key="'lp-'+d.peer.id"
             :class="['node', 'peer', 'status-' + peerStatusClass(d.peer)]"
             :transform="'translate('+d.x+','+d.y+')'"
             @mouseenter="showPeerTooltip($event, d.peer)"
             @mousemove="movePeerTooltip($event)"
             @mouseleave="hidePeerTooltip">
            <circle class="node-bg" :r="PEER_ICON_R - 2" />
            <circle class="node-ring" fill="none" :r="PEER_ICON_R" />
            <g class="node-icon" transform="translate(-6,-6) scale(0.5)"
               fill="none" stroke="currentColor" stroke-width="2"
               stroke-linecap="round" stroke-linejoin="round"
               v-html="peerDeviceIconMarkup(d.peer.deviceType)" />
            <!-- Written outward from the hub (radialPeerLabel). Inline
                 text-anchor, because the stylesheet's .live-label centres
                 and a presentation attribute would lose to it. -->
            <text class="live-label" :x="d.label.x" :y="d.label.nameY"
                  :style="{ textAnchor: d.label.anchor }">{{ d.peer.name || t('topology.unknown_peer') }}</text>
            <text v-if="d.sub" class="live-ip" :x="d.label.x" :y="d.label.ipY"
                  :style="{ textAnchor: d.label.anchor }">{{ d.sub }}</text>
          </g>
        </template>

        <!-- Tier 2 ("viele Peers", 9–40): small dots only, sorted connected-
             before-stale — name/IP/status/DNS name only on hover, or the
             orbit turns back into the same label clutter tier 1 avoids. -->
        <template v-else-if="peerTier === 'orbit'">
          <circle v-for="d in livePeerLayout" :key="'lp-'+d.peer.id"
                  :cx="d.x" :cy="d.y" :r="LIVE_DOT_R"
                  :class="['node', 'peer', 'status-' + peerStatusClass(d.peer)]"
                  @mouseenter="showPeerTooltip($event, d.peer)"
                  @mousemove="movePeerTooltip($event)"
                  @mouseleave="hidePeerTooltip" />
        </template>

        <!-- Tier 3 ("eingeklappt", >40): a single summary node, same box
             style as a network node, with the three counts and a simple
             proportional bar — numbers are the actual status indicator here
             (never color alone), the bar just reinforces it. -->
        <g v-if="peerSummaryLayout" class="node network"
           :transform="'translate('+peerSummaryLayout.x+','+peerSummaryLayout.y+')'">
          <rect class="node-ring" :x="-NODE_HALF_W" :y="-NODE_HALF_H"
                :width="NODE_HALF_W*2" :height="NODE_HALF_H*2" :rx="NODE_RX" />
          <rect class="node-bg" :x="-NODE_HALF_W+2" :y="-NODE_HALF_H+2"
                :width="NODE_HALF_W*2-4" :height="NODE_HALF_H*2-4" :rx="NODE_RX-2" />
          <text class="node-label mono" y="4">{{ peerStatusCounts.connected }}/{{ peerStatusCounts.stale }}/{{ peerStatusCounts.disconnected }}</text>
          <text class="hub-label" :y="NODE_HALF_H + 16">{{ t('topology.peer_summary_title') }}</text>
          <g :transform="'translate('+(-NODE_HALF_W+4)+','+(NODE_HALF_H+22)+')'">
            <rect class="peer-summary-bar-bg" width="64" height="4" rx="2" />
            <rect class="peer-summary-bar-connected" height="4" rx="2"
                  :width="peerSummaryBarSegment('connected')" />
            <rect class="peer-summary-bar-stale" height="4" rx="2"
                  :x="peerSummaryBarSegment('connected')" :width="peerSummaryBarSegment('stale')" />
          </g>
          <title>{{ t('topology.peer_summary_title') }}: {{ peerStatusCounts.connected }} {{ t('topology.peer_status_connected') }}, {{ peerStatusCounts.stale }} {{ t('topology.peer_status_stale') }}, {{ peerStatusCounts.disconnected }} {{ t('topology.peer_status_disconnected') }}</title>
        </g>

        <!-- edge-hub-radial-topology: edge hub-to-peer links, same visual
             language as the central hub's own live-peer links. -->
        <path v-for="d in edgeHubPeerLayout" :key="'ehpl-'+d.peer.id"
              :class="peerLinkClass(d.peer)"
              :style="nodeFocusStyle(edgeHubIsRelevant(d.hub.id))"
              :d="linkPath(edgeHubById.get(d.hub.id).x, edgeHubById.get(d.hub.id).y, d.x, d.y, 0.1)" />

        <!-- edge-hub-radial-topology: a secondary, smaller hub node per
             EdgeHub, status shown as both ring color AND the label text
             below (never color-only, CLAUDE.md). Dimmed via nodeFocusStyle
             like every other node once an unrelated site is drilled into —
             bug report 2026-10-19: without this an edge hub stayed at full
             opacity right on top of a drilled-into central network's
             resource column, reading as a layout collision rather than two
             separately-focused clusters. -->
        <g v-for="item in edgeHubLayout" :key="'eh-'+item.hub.id"
           :transform="'translate('+item.x+','+item.y+')'"
           :style="nodeFocusStyle(edgeHubIsRelevant(item.hub.id))"
           @mouseenter="showEdgeHubTooltip($event, item.hub)"
           @mousemove="moveEdgeHubTooltip($event)"
           @mouseleave="hideEdgeHubTooltip">
          <circle class="hub-core" :r="EDGE_HUB_R - 4" />
          <!-- The same constellation mark as the central hub, scaled to this smaller core. -->
          <g class="hub-mark" transform="translate(-12,-12) scale(0.19)" style="pointer-events:none">
            <path d="M27 102 L53 90 L71 64 L99 46 M71 64 L65 33" fill="none" stroke-width="3.4" stroke-linecap="round" stroke-linejoin="round" />
            <circle cx="27" cy="102" r="5" />
            <circle cx="53" cy="90" r="4.5" />
            <circle cx="71" cy="64" r="6" />
            <circle cx="99" cy="46" r="5" />
            <circle cx="65" cy="33" r="9" />
          </g>
          <circle fill="none" :r="EDGE_HUB_R"
                  :style="edgeHubRingStyle(item.hub)" />
          <text class="hub-label" :y="EDGE_HUB_R + 15">{{ item.hub.name }}</text>
          <text class="hub-endpoint" :y="EDGE_HUB_R + 28">{{ edgeHubStateText(item.hub) }}</text>
        </g>

        <!-- edge-hub-radial-topology: peers that dial an edge hub, fanned
             locally around it — same dot style as tier 2's central orbit. -->
        <template v-for="d in edgeHubPeerLayout" :key="'ehp-'+d.peer.id">
          <g v-if="d.label"
             :class="['node', 'peer', 'status-' + peerStatusClass(d.peer)]"
             :style="nodeFocusStyle(edgeHubIsRelevant(d.hub.id))"
             :transform="'translate('+d.x+','+d.y+')'"
             @mouseenter="showPeerTooltip($event, d.peer)"
             @mousemove="movePeerTooltip($event)"
             @mouseleave="hidePeerTooltip">
            <circle class="node-bg" :r="PEER_ICON_R - 2" />
            <circle class="node-ring" fill="none" :r="PEER_ICON_R" />
            <g class="node-icon" transform="translate(-6,-6) scale(0.5)"
               fill="none" stroke="currentColor" stroke-width="2"
               stroke-linecap="round" stroke-linejoin="round"
               v-html="peerDeviceIconMarkup(d.peer.deviceType)" />
            <text class="live-label" :x="d.label.x" :y="d.label.nameY"
                  :style="{ textAnchor: d.label.anchor }">{{ d.peer.name || t('topology.unknown_peer') }}</text>
            <text v-if="d.sub" class="live-ip" :x="d.label.x" :y="d.label.ipY"
                  :style="{ textAnchor: d.label.anchor }">{{ d.sub }}</text>
          </g>
          <circle v-else
                  :cx="d.x" :cy="d.y" :r="LIVE_DOT_R"
                  :class="['node', 'peer', 'status-' + peerStatusClass(d.peer)]"
                  :style="nodeFocusStyle(edgeHubIsRelevant(d.hub.id))"
                  @mouseenter="showPeerTooltip($event, d.peer)"
                  @mousemove="movePeerTooltip($event)"
                  @mouseleave="hidePeerTooltip" />
        </template>

        <!-- Gateway-peer nodes — router silhouette (box, not circle): a shared
             site router groups every network routed through it into one spoke. -->
        <g v-for="item in gatewayLayout" :key="item.gateway.gatewayPeerId"
           :class="['node', item.gateway.gatewayOnline ? 'live' : 'disabled']"
           :style="nodeFocusStyle(item.gateway.gatewayPeerId === expandedGatewayId)"
           @click="onGatewayClick(item.gateway.gatewayPeerId)"
           @mouseenter="showGatewayTooltip($event, item.gateway)"
           @mousemove="moveGatewayTooltip($event)"
           @mouseleave="hideGatewayTooltip"
           :transform="'translate('+item.x+','+item.y+')'">
          <rect class="node-ring" :x="-NODE_HALF_W" :y="-NODE_HALF_H"
                :width="NODE_HALF_W*2" :height="NODE_HALF_H*2" :rx="NODE_RX"
                :style="gatewayRingStyle(item)" />
          <rect class="node-bg" :x="-NODE_HALF_W+2" :y="-NODE_HALF_H+2"
                :width="NODE_HALF_W*2-4" :height="NODE_HALF_H*2-4" :rx="NODE_RX-2" />
          <g class="node-icon" transform="translate(-9.6,-9.6) scale(0.8)"
             fill="none" stroke="currentColor" stroke-width="2"
             stroke-linecap="round" stroke-linejoin="round"
             v-html="routerIconMarkup()" />
          <text class="node-label" :y="labelY(item, 0)">{{ item.gateway.gatewayPeerName }}</text>
          <text v-if="item.gateway.sites.length > 1"
                style="font-family: var(--font-mono); font-size: 10px; font-weight: 700;
                       fill: var(--accent); text-anchor: middle; pointer-events: none"
                :y="labelY(item, 1, NODE_HALF_H + 27)">{{ item.gateway.sites.length }} {{ t('topology.networks_short') }}</text>
        </g>

        <!-- Network boxes — direct hub spokes, plus whichever gateway's group is expanded -->
        <g v-for="item in visibleNetworks" :key="item.site.id"
           class="node network"
           :style="nodeFocusStyle(item.site.id === expandedSiteId, !item.expanded && item.count === 0 ? 'opacity: 0.55' : '')"
           @click="onNetworkClick(item.site)"
           @mouseenter="showNetworkTooltip($event, item.site)"
           @mousemove="moveNetworkTooltip($event)"
           @mouseleave="hideNetworkTooltip"
           :transform="'translate('+item.x+','+item.y+')'">
          <rect class="node-ring" :x="-NODE_HALF_W" :y="-NODE_HALF_H"
                :width="NODE_HALF_W*2" :height="NODE_HALF_H*2" :rx="NODE_RX"
                :style="networkRingStyle(item)" />
          <rect class="node-bg" :x="-NODE_HALF_W+2" :y="-NODE_HALF_H+2"
                :width="NODE_HALF_W*2-4" :height="NODE_HALF_H*2-4" :rx="NODE_RX-2" />

          <g v-if="!item.expanded">
            <g class="node-icon" transform="translate(-6,-11) scale(0.45)"
               fill="none" stroke="currentColor" stroke-width="2.5"
               stroke-linecap="round" stroke-linejoin="round"
               v-html="isPartner(item.site) ? partnerIconMarkup() : networkIconMarkup()" />
            <text :style="'font-family: var(--font-mono); font-size: 12px; font-weight: 700; text-anchor: middle; dominant-baseline: central; user-select: none; fill: ' + (item.count === 0 ? 'var(--fg3)' : 'var(--accent)')"
                  y="6">{{ item.count }}</text>
          </g>
          <g v-else-if="item.site.id === expandedSiteId && siteResourceLoading !== item.site.id && resourceLayout.length === 0 && item.count > 0">
            <g class="node-icon" transform="translate(-6,-11) scale(0.45)"
               fill="none" stroke="currentColor" stroke-width="2.5"
               stroke-linecap="round" stroke-linejoin="round"
               v-html="networkIconMarkup()" />
            <text style="font-family: var(--font-mono); font-size: 12px; font-weight: 700;
                         fill: var(--fg3); text-anchor: middle; dominant-baseline: central;
                         user-select: none"
                  y="6">{{ item.count }}</text>
          </g>
          <g v-else class="node-icon"
             transform="translate(-8.8,-8.8) scale(0.73)"
             fill="none" stroke="currentColor" stroke-width="2"
             stroke-linecap="round" stroke-linejoin="round"
             v-html="networkIconMarkup()" />

          <text class="node-label" :y="labelY(item, 0)">{{ item.site.name }}</text>
          <text v-if="isPartner(item.site)" class="node-label"
                :y="labelY(item, 1, NODE_HALF_H + 28)" style="fill: var(--fg3); font-size: 10px">{{ t('topology.partner') }}</text>
          <text v-if="item.site.id === expandedSiteId && siteResourceLoading !== item.site.id && resourceLayout.length === 0 && item.count > 0"
                class="node-label" :y="NODE_HALF_H + 29"
                style="fill: var(--fg3); font-size: 10px">{{ t('topology.resources_hidden_cap') }}</text>
        </g>

        <!-- edge-hub-radial-topology follow-up (bug report 2026-10-19):
             opaque backdrop, same color as the card itself, behind the
             resource fan — occludes a dimmed-but-still-visible node (an
             edge hub, say) that happens to sit underneath it, rather than
             letting the two visually collide. -->
        <rect v-if="resourceBackdropRect" :x="resourceBackdropRect.x" :y="resourceBackdropRect.y"
              :width="resourceBackdropRect.width" :height="resourceBackdropRect.height"
              rx="8" style="fill: var(--surface); pointer-events: none" />

        <!-- Network-to-resource tree (expanded network only), drawn AFTER
             every hub/gateway/network node above so it paints on top of
             them instead of under — bug report 2026-10-03: a column-2+
             connecting line visually ran underneath an unrelated gateway
             node it happened to cross. One rounded-corner path per resource
             row, network box → spine → this row's icon — see
             resourceBranchPath's own doc comment for why this is one path
             per row instead of three shared <line> elements. -->
        <path v-for="item in resourceLayout" :key="'rl-'+item.resource.id"
              class="link" style="opacity:0.45"
              :d="resourceBranchPath(item)" />

        <!-- Resource rows (expanded network only) — icon + name, "netzplan"
             list style. Hover still surfaces IP/ports via the same tooltip
             as before, just triggered off a row instead of a circle.
             topology-resource-ring: status comes from the site's gateway
             (resourceReachability) — "unknown" (no gateway at this site)
             keeps the old neutral accent ring, "down" additionally dashes
             the ring and dims icon/label (never color-only), "live" is a
             closed, solid green ring. -->
        <g v-for="item in resourceLayout" :key="item.resource.id"
           :class="['node', 'resource', 'reachability-' + resourceReachability(item)]"
           @click="onResourceClick(item.resource.siteId, item.resource.id)"
           @mouseenter="showTooltip($event, item.resource, resourceReachability(item))"
           @mousemove="moveTooltip($event)"
           @mouseleave="hideTooltip"
           :transform="'translate('+item.x+','+item.y+')'">
          <circle class="node-bg" :r="RESOURCE_ICON_R - 2" />
          <circle class="node-ring" fill="none" :r="RESOURCE_ICON_R" />
          <g class="node-icon" transform="translate(-6,-6) scale(0.5)"
             fill="none" stroke="currentColor" stroke-width="2"
             stroke-linecap="round" stroke-linejoin="round"
             v-html="resourceIconMarkup(item.resource.type)" />
          <text class="node-label"
                :x="item.dir > 0 ? RESOURCE_ICON_R + 6 : -(RESOURCE_ICON_R + 6)"
                y="4"
                :style="'text-anchor:' + (item.dir > 0 ? 'start' : 'end')">{{ truncateResourceName(item.resource.name) }}</text>
        </g>

        <!-- Hint -->
        <text v-if="!expandedGatewayId && !expandedSiteId" :x="viewBoxRect.x + viewBoxRect.w - CONTENT_PAD" :y="viewBoxRect.y + viewBoxRect.h - CONTENT_PAD"
              style="font-family:var(--font-sans);font-size:11px;fill:var(--fg3);text-anchor:end;pointer-events:none">
          {{ t('topology.expand_hint') }}
        </text>
      </svg>

      <!-- Gateway hover tooltip -->
      <div v-if="gatewayTooltip" :style="{
             position: 'absolute',
             left: gatewayTooltip.x + 'px',
             top: gatewayTooltip.y + 'px',
             pointerEvents: 'none',
             zIndex: 10,
             background: 'var(--surface-2)',
             border: '1px solid var(--border)',
             borderRadius: 'var(--radius-sm)',
             padding: '6px 10px',
             boxShadow: 'var(--shadow-md, 0 4px 12px rgba(0,0,0,0.3))',
             maxWidth: '220px',
           }">
        <div style="font-weight: 600; font-size: var(--text-sm); color: var(--fg1); margin-bottom: 4px">
          {{ gatewayTooltip.gateway.gatewayPeerName }}
        </div>
        <div style="font-size: var(--text-xs); color: var(--fg3); font-family: var(--font-sans); text-transform: none; letter-spacing: 0">
          <div v-if="!portal && gatewayTooltip.gateway.gatewayIp" style="margin-bottom: 2px">
            <span :style="gatewayTooltip.gateway.gatewayOnline ? 'color:var(--success-fg)' : 'color:var(--fg3)'"
                  style="font-size:9px">{{ gatewayTooltip.gateway.gatewayOnline ? '●' : '○' }}</span>
            <span style="font-family: var(--font-mono); color: var(--fg2)">{{ gatewayTooltip.gateway.gatewayIp }}</span>
          </div>
          <div v-if="portal">
            <span :style="gatewayTooltip.gateway.gatewayOnline ? 'color:var(--success-fg)' : 'color:var(--fg3)'"
                  style="font-size:9px">{{ gatewayTooltip.gateway.gatewayOnline ? '●' : '○' }}</span>
            {{ gatewayTooltip.gateway.gatewayOnline ? t('topology.portal_connected') : t('topology.portal_disconnected') }}
          </div>
          <div v-else>{{ gatewayTooltip.gateway.gatewayLastSeenAt ? t('topology.handshake', { when: relativeTime(gatewayTooltip.gateway.gatewayLastSeenAt) }) : t('topology.no_handshake') }}</div>
          <div style="margin-top: 2px">{{ gatewayTooltip.gateway.sites.length }} {{ t('topology.networks_short') }}</div>
        </div>
      </div>

      <!-- Network hover tooltip -->
      <div v-if="networkTooltip" :style="{
             position: 'absolute',
             left: networkTooltip.x + 'px',
             top: networkTooltip.y + 'px',
             pointerEvents: 'none',
             zIndex: 10,
             background: 'var(--surface-2)',
             border: '1px solid var(--border)',
             borderRadius: 'var(--radius-sm)',
             padding: '6px 10px',
             boxShadow: 'var(--shadow-md, 0 4px 12px rgba(0,0,0,0.3))',
             maxWidth: '220px',
           }">
        <div style="font-weight: 600; font-size: var(--text-sm); color: var(--fg1); margin-bottom: 4px">
          {{ networkTooltip.site.name }}
        </div>
        <div v-if="isPartner(networkTooltip.site)" style="font-size: var(--text-xs); margin-bottom: 4px; color: var(--fg2)">
          {{ t('topology.partner_tooltip') }}
        </div>
        <div v-if="networkTooltip.site.cidr" style="font-family: var(--font-mono); font-size: var(--text-xs); color: var(--fg2)">
          {{ (networkTooltip.site.cidrs || [networkTooltip.site.cidr]).join(", ") }}
        </div>
      </div>

      <!-- Resource hover tooltip -->
      <div v-if="tooltip" :style="{
             position: 'absolute',
             left: tooltip.x + 'px',
             top: tooltip.y + 'px',
             pointerEvents: 'none',
             zIndex: 10,
             background: 'var(--surface-2)',
             border: '1px solid var(--border)',
             borderRadius: 'var(--radius-sm)',
             padding: '6px 10px',
             boxShadow: 'var(--shadow-md, 0 4px 12px rgba(0,0,0,0.3))',
             maxWidth: '220px',
           }">
        <div style="font-weight: 600; font-size: var(--text-sm); color: var(--fg1); margin-bottom: 4px">
          {{ tooltip.resource.name }}
        </div>
        <div style="font-family: var(--font-mono); font-size: var(--text-xs); color: var(--fg2); margin-bottom: 2px">
          {{ tooltip.resource.ip }}
        </div>
        <!-- topology-resource-ring: this is gateway liveness, not a check of
             the resource itself — the wording says so explicitly, or a green
             dot here would promise more than the data backs up. -->
        <!-- An external network is reached through the hub's own address; it has no
             gateway by design, so "no gateway configured" would be the wrong thing to say. -->
        <div v-if="isExternalResource(tooltip.resource)" style="font-size: var(--text-xs); margin-bottom: 4px; color: var(--fg2)">
          <span style="font-size: 9px; color: var(--fg3)">→</span> {{ t('topology.resource_via_hub') }}
        </div>
        <div v-else style="font-size: var(--text-xs); margin-bottom: 4px">
          <span :style="'color:' + (tooltip.reachability === 'live' ? 'var(--success-fg)' : 'var(--fg3)')"
                style="font-size:9px">{{ tooltip.reachability === 'live' ? '●' : tooltip.reachability === 'down' ? '◌' : '○' }}</span>
          <span :style="'color:' + (tooltip.reachability === 'down' ? 'var(--fg3)' : 'var(--fg2)')">
            {{ tooltip.reachability === 'live' ? t('topology.resource_gateway_live')
               : tooltip.reachability === 'down' ? t('topology.resource_gateway_down')
               : t('topology.resource_gateway_unknown') }}
          </span>
        </div>
        <div v-if="tooltip.resource.portLabels && tooltip.resource.portLabels.length > 0"
             style="font-family: var(--font-mono); font-size: var(--text-xs); color: var(--fg3); line-height: 1.5">
          <div v-for="p in tooltip.resource.portLabels" :key="p">{{ p }}</div>
        </div>
        <div v-else style="font-size: var(--text-xs); color: var(--fg3); font-family: var(--font-sans); text-transform: none; letter-spacing: 0">
          {{ t('topology.no_ports') }}
        </div>
      </div>

      <!-- topology-peer-detail-levels, tier 2: hover detail for an orbit
           dot — device icon, name, IP, status with relative time, and the
           DNS short name when the resolver is on (never a raw peer name —
           dnsFqdn is already the slugified form). -->
      <div v-if="peerTooltip" :style="{
             position: 'absolute',
             left: peerTooltip.x + 'px',
             top: peerTooltip.y + 'px',
             pointerEvents: 'none',
             zIndex: 10,
             background: 'var(--surface-2)',
             border: '1px solid var(--border)',
             borderRadius: 'var(--radius-sm)',
             padding: '6px 10px',
             boxShadow: 'var(--shadow-md, 0 4px 12px rgba(0,0,0,0.3))',
             maxWidth: '220px',
           }">
        <div style="font-weight: 600; font-size: var(--text-sm); color: var(--fg1); margin-bottom: 4px; display: flex; align-items: center; gap: 6px">
          <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor"
               stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"
               class="node-icon" style="flex-shrink: 0" v-html="peerDeviceIconMarkup(peerTooltip.peer.deviceType)"></svg>
          {{ peerTooltip.peer.name || t('topology.unknown_peer') }}
          <span v-if="peerTooltip.peer.isRoadwarrior" class="badge badge-neutral" style="font-weight: 400">{{ t('peers.roadwarrior_badge') }}</span>
        </div>
        <div v-if="peerTooltip.peer.assignedIp || peerTooltip.peer.assignedIpv6" class="mono" style="font-size: var(--text-xs); color: var(--fg2); margin-bottom: 2px">
          {{ peerTooltip.peer.assignedIp || peerTooltip.peer.assignedIpv6 }}
        </div>
        <div style="font-size: var(--text-xs); color: var(--fg2); margin-bottom: 2px">
          {{ peerTooltipDetail(peerTooltip.peer) }}
        </div>
        <div v-if="peerTooltip.peer.dnsFqdn" class="mono" style="font-size: var(--text-xs); color: var(--fg3)">
          {{ peerTooltip.peer.dnsFqdn }}
        </div>
      </div>

      <!-- edge-hub-radial-topology: edge hub hover tooltip -->
      <div v-if="edgeHubTooltip" :style="{
             position: 'absolute',
             left: edgeHubTooltip.x + 'px',
             top: edgeHubTooltip.y + 'px',
             pointerEvents: 'none',
             zIndex: 10,
             background: 'var(--surface-2)',
             border: '1px solid var(--border)',
             borderRadius: 'var(--radius-sm)',
             padding: '6px 10px',
             boxShadow: 'var(--shadow-md, 0 4px 12px rgba(0,0,0,0.3))',
             maxWidth: '220px',
           }">
        <div style="font-weight: 600; font-size: var(--text-sm); color: var(--fg1); margin-bottom: 4px">
          {{ edgeHubTooltip.hub.name }}
        </div>
        <div style="font-size: var(--text-xs); color: var(--fg2)">
          <span :style="edgeHubTooltip.hub.enabled && edgeHubTooltip.hub.reportState !== 'STALE' && edgeHubTooltip.hub.reportState !== 'NEVER' ? 'color:var(--success-fg)' : 'color:var(--fg3)'"
                style="font-size:9px">{{ edgeHubTooltip.hub.enabled && edgeHubTooltip.hub.reportState !== 'STALE' ? '●' : '○' }}</span>
          {{ edgeHubStateText(edgeHubTooltip.hub) }}
        </div>
      </div>
    </div>
  `,
  mounted() {
    window.addEventListener("keydown", this.onKeyDown);
  },
  beforeUnmount() {
    window.removeEventListener("keydown", this.onKeyDown);
  },
  // Expose constants to template via data so Vue can see them.
  created() {
    this.CX = CX; this.CY = CY;
    this.HUB_R = HUB_R;
    this.NODE_HALF_W = NODE_HALF_W; this.NODE_HALF_H = NODE_HALF_H; this.NODE_RX = NODE_RX;
    this.RESOURCE_ICON_R = RESOURCE_ICON_R; this.LIVE_DOT_R = LIVE_DOT_R;
    this.PEER_ICON_R = PEER_ICON_R;
    this.CONTENT_PAD = CONTENT_PAD;
    this.EDGE_HUB_R = EDGE_HUB_R;
  },
});
