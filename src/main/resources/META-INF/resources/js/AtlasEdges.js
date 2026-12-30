// Edge aggregation for the Atlas diagram. No imports on purpose: the module is
// plain data in, plain data out, so scripts/atlas-edges.test.mjs can load it
// under node without the browser-only Vue build.
//
// With ~20 users and ~60 resources the default view drew one line per grant,
// all of them leaving the same "Mobile / Roaming" circle — a bouquet. Until the
// viewer asks about something specific, several grants from one subject into
// one site are drawn as a single line carrying the count; hover, selection and
// zoom bring the individual lines back. The data is untouched — only what is
// drawn changes.
//
// One group per (subject, target circle, kind). Kinds are never merged: each
// keeps its own colour and stroke, so a role grant and a direct grant into the
// same site stay two visible lines instead of one swallowing the other.

/** Zoom factor at and above which every grant is drawn individually. */
export const EXPAND_SCALE = 1.6;

/**
 * @param {Array} edges  graph edges ({ subjectId, resourceId, kind, ... })
 * @param {Object} ctx
 * @param {(id: string) => (string|undefined)} ctx.circleOfSubject  circle holding the subject node
 * @param {(id: string) => (string|undefined)} ctx.circleOfResource circle holding the resource node
 * @param {(edge: Object) => boolean} [ctx.expand] true = draw this edge individually
 * @returns {{ singles: Array, groups: Array<{key: string, subjectId: string, circleId: string, kind: string, edges: Array, count: number}> }}
 */
export function aggregateEdges(edges, { circleOfSubject, circleOfResource, expand = () => false }) {
  const singles = [];
  const byKey = new Map();
  const order = []; // one slot per edge, so singles keep the input order
  for (const e of edges) {
    const from = circleOfSubject(e.subjectId);
    const to = e.kind === "network-grant" ? undefined : circleOfResource(e.resourceId);
    const mergeable = e.kind !== "network-grant" && !expand(e) && from && to && from !== to;
    if (!mergeable) {
      order.push({ single: e });
      continue;
    }
    const key = [e.subjectId, to, e.kind].join("|");
    let g = byKey.get(key);
    if (!g) {
      g = { key, subjectId: e.subjectId, circleId: to, kind: e.kind, edges: [], count: 0 };
      byKey.set(key, g);
    }
    g.edges.push(e);
    g.count++;
    order.push({ group: g, edge: e });
  }
  const groups = [];
  for (const o of order) {
    if (o.single) singles.push(o.single);
    else if (o.group.count === 1) singles.push(o.edge); // a count of one says nothing a line does not
  }
  for (const g of byKey.values()) if (g.count > 1) groups.push(g);
  return { singles, groups };
}

/**
 * Whether a network-grant edge is drawn now. They stay out of the default view (the circle
 * highlight and arrow would otherwise sit on every network all the time), and appear when
 * the viewer asks about them: the granted user is selected, the granted site is selected,
 * the grant's own table row is hovered, or — for a role grant — that role is the one picked
 * in the role dropdown, which is exactly "show me what this role gets".
 */
export function networkGrantShown(edge, { selectedUserId, selectedSiteId, selectedRoleId, hovered }) {
  if (edge.kind !== "network-grant") return true;
  return !!((selectedUserId && edge.subjectId === selectedUserId)
    || (selectedSiteId && edge.siteId === selectedSiteId)
    || (selectedRoleId && edge.roleId === selectedRoleId)
    || hovered);
}

/** Whether an edge reaches this resource: directly, or as a network grant on its site. */
function reaches(edge, resource) {
  if (edge.kind === "network-grant") return !!resource.siteId && edge.siteId === resource.siteId;
  return edge.resourceId === resource.id;
}

/**
 * What one user can reach through all grants combined. A network grant carries no
 * resourceId, so counting the edges' resources alone would report 0 for a user who
 * reaches a whole site.
 *
 * @returns {{ resources: number, sites: number, grants: number, hasNetworkGrant: boolean }}
 */
export function blastRadius(graph, userId) {
  const grants = graph.edges.filter((e) => e.subjectType === "user" && e.subjectId === userId);
  const networks = grants.filter((e) => e.kind === "network-grant");
  const reached = graph.resources.filter((r) => grants.some((e) => reaches(e, r)));
  // A granted site counts even while it holds no resource yet.
  const sites = new Set([...networks.map((e) => e.siteId), ...reached.map((r) => r.siteId)].filter(Boolean));
  return { resources: reached.length, sites: sites.size, grants: grants.length, hasNetworkGrant: networks.length > 0 };
}

/**
 * The subject's other grants on the same target, or null if there are none.
 * `redundant` only if they cover every port of this one: a second grant on other
 * ports is no reason to revoke this one.
 *
 * @returns {null | { kinds: string[], redundant: boolean }}
 */
export function otherGrantsCovering(graph, edge) {
  const resource = graph.resources.find((r) => r.id === edge.resourceId);
  const others = graph.edges.filter((e) => {
    if (e === edge || e.subjectType !== edge.subjectType || e.subjectId !== edge.subjectId) return false;
    if (edge.kind === "network-grant") return e.kind === "network-grant" && e.siteId === edge.siteId;
    return !!resource && reaches(e, resource);
  });
  if (others.length === 0) return null;
  const covered = new Set(others.flatMap((e) => e.portDetails.map((p) => p.id)));
  const redundant = others.some((e) => e.allPorts)
    || (!edge.allPorts && edge.portDetails.every((p) => covered.has(p.id)));
  return { kinds: [...new Set(others.map((e) => e.kind))], redundant };
}

/**
 * What an admin may want to look at: resources and users no grant names, and
 * grants that open a whole network. It speaks about grants, not about access:
 * the graph does not say whether a user is disabled or a device is online.
 *
 * @returns {{ resources: Array, users: Array,
 *   networks: Array<{siteId: string, siteName: string, roleId: string, roleName: string, users: number}>, total: number }}
 */
export function accessGaps(graph) {
  const resources = graph.resources.filter((r) => !graph.edges.some((e) => reaches(e, r)));
  const granted = new Set(graph.edges.filter((e) => e.subjectType === "user").map((e) => e.subjectId));
  const users = graph.users.filter((u) => !granted.has(u.id));

  const siteNames = new Map((graph.sites || []).map((s) => [s.id, s.name]));
  const byGrant = new Map();
  for (const e of graph.edges) {
    if (e.kind !== "network-grant") continue;
    const key = e.siteId + "|" + e.roleId;
    if (!byGrant.has(key)) byGrant.set(key, { edge: e, members: new Set() });
    byGrant.get(key).members.add(e.subjectId);
  }
  const networks = [...byGrant.values()]
    .map(({ edge, members }) => ({
      siteId: edge.siteId, siteName: siteNames.get(edge.siteId) || edge.siteId,
      roleId: edge.roleId, roleName: edge.roleName, users: members.size,
    }))
    .sort((a, b) => b.users - a.users || a.siteName.localeCompare(b.siteName));

  return { resources, users, networks, total: resources.length + users.length + networks.length };
}
