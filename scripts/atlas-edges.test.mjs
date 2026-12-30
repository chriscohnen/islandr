// node --test scripts/atlas-edges.test.mjs
// No dependencies, like check-templates.mjs: node's own test runner.
import test from "node:test";
import assert from "node:assert/strict";
import { aggregateEdges, EXPAND_SCALE } from "../src/main/resources/META-INF/resources/js/AtlasEdges.js";

const circles = { u1: "mobile", u2: "mobile", gw: "siteA", r1: "siteA", r2: "siteA", r3: "siteB", r4: "siteB" };
const ctx = (extra = {}) => ({
  circleOfSubject: (id) => circles[id],
  circleOfResource: (id) => circles[id],
  ...extra,
});
const edge = (subjectId, resourceId, kind = "role-grant", roleId = "") => ({ subjectType: "user", subjectId, resourceId, kind, roleId });

test("several grants from one user into one site become one counted group", () => {
  const { singles, groups } = aggregateEdges([edge("u1", "r1"), edge("u1", "r2")], ctx());
  assert.equal(singles.length, 0);
  assert.equal(groups.length, 1);
  assert.equal(groups[0].count, 2);
  assert.equal(groups[0].circleId, "siteA");
  assert.equal(groups[0].edges.length, 2);
});

test("grants into different sites stay separate groups", () => {
  const { groups } = aggregateEdges([edge("u1", "r1"), edge("u1", "r2"), edge("u1", "r3"), edge("u1", "r4")], ctx());
  assert.deepEqual(groups.map((g) => [g.circleId, g.count]).sort(), [["siteA", 2], ["siteB", 2]]);
});

test("kinds are never merged: each keeps its own line", () => {
  const { groups } = aggregateEdges([
    edge("u1", "r1", "role-grant"), edge("u1", "r2", "role-grant"),
    edge("u1", "r1", "user-grant"), edge("u1", "r2", "user-grant"),
  ], ctx());
  assert.equal(groups.length, 2);
  assert.deepEqual(groups.map((g) => g.kind).sort(), ["role-grant", "user-grant"]);
});

test("a single grant stays an ordinary line, no count of one", () => {
  const { singles, groups } = aggregateEdges([edge("u1", "r1"), edge("u2", "r2")], ctx());
  assert.equal(groups.length, 0);
  assert.equal(singles.length, 2);
});

test("network grants are never aggregated", () => {
  const ng = (s) => ({ subjectType: "user", subjectId: s, siteId: "siteA", kind: "network-grant" });
  const { singles, groups } = aggregateEdges([ng("u1"), ng("u2")], ctx());
  assert.equal(groups.length, 0);
  assert.equal(singles.length, 2);
});

test("expand() draws the matching edges individually and aggregates the rest", () => {
  const edges = [edge("u1", "r1"), edge("u1", "r2"), edge("u2", "r1"), edge("u2", "r2")];
  const { singles, groups } = aggregateEdges(edges, ctx({ expand: (e) => e.subjectId === "u1" }));
  assert.deepEqual(singles.map((e) => e.subjectId), ["u1", "u1"]);
  assert.equal(groups.length, 1);
  assert.equal(groups[0].subjectId, "u2");
});

test("a subject inside the target circle is not aggregated into a self-loop", () => {
  const { singles, groups } = aggregateEdges([edge("gw", "r1", "site-grant"), edge("gw", "r2", "site-grant")], ctx());
  assert.equal(groups.length, 0);
  assert.equal(singles.length, 2);
});

test("edges to nodes the layout does not know stay singles", () => {
  const { singles, groups } = aggregateEdges([edge("u1", "ghost"), edge("u1", "ghost2")], ctx());
  assert.equal(groups.length, 0);
  assert.equal(singles.length, 2);
});

test("the input order of singles is kept", () => {
  const { singles } = aggregateEdges([edge("u1", "r1"), edge("u2", "r3"), edge("u1", "r2")], ctx({ expand: (e) => e.subjectId === "u2" }));
  assert.equal(singles.length, 1); // u1→r1 + u1→r2 aggregate, u2→r3 expanded
  assert.equal(singles[0].subjectId, "u2");
});

test("the expand scale is above the default view scale", () => {
  assert.ok(EXPAND_SCALE > 1);
});

import { networkGrantShown } from "../src/main/resources/META-INF/resources/js/AtlasEdges.js";

const ng = { kind: "network-grant", subjectId: "u1", siteId: "siteA", roleId: "everyone" };
const none = { selectedUserId: null, selectedSiteId: null, selectedRoleId: "", hovered: false };

test("a network grant stays out of the default view", () => {
  assert.equal(networkGrantShown(ng, none), false);
});

test("it appears for its user, its site, its table row, and its role picked in the dropdown", () => {
  assert.equal(networkGrantShown(ng, { ...none, selectedUserId: "u1" }), true);
  assert.equal(networkGrantShown(ng, { ...none, selectedSiteId: "siteA" }), true);
  assert.equal(networkGrantShown(ng, { ...none, hovered: true }), true);
  assert.equal(networkGrantShown(ng, { ...none, selectedRoleId: "everyone" }), true);
});

test("another role, user or site does not bring it in; other edge kinds are never affected", () => {
  assert.equal(networkGrantShown(ng, { ...none, selectedRoleId: "ops" }), false);
  assert.equal(networkGrantShown(ng, { ...none, selectedUserId: "u2", selectedSiteId: "siteB" }), false);
  assert.equal(networkGrantShown({ kind: "role", subjectId: "u1" }, none), true);
});

import { blastRadius, otherGrantsCovering } from "../src/main/resources/META-INF/resources/js/AtlasEdges.js";

const graph = (edges) => ({
  resources: [
    { id: "r1", siteId: "siteA" }, { id: "r2", siteId: "siteA" },
    { id: "r3", siteId: "siteB" }, { id: "r4", siteId: null },
  ],
  edges,
});
const portEdge = (kind, ports, extra = {}) => ({
  subjectType: "user", subjectId: "u1", resourceId: "r1", siteId: null, kind,
  allPorts: ports === "all", portDetails: ports === "all" ? [] : ports.map((id) => ({ id })), ...extra,
});
const wholeSite = (siteId, subjectId = "u1") =>
  ({ subjectType: "user", subjectId, resourceId: null, siteId, kind: "network-grant", allPorts: true, portDetails: [] });

test("blast radius: a network grant reaches every resource of its site", () => {
  assert.deepEqual(blastRadius(graph([wholeSite("siteA")]), "u1"),
    { resources: 2, sites: 1, grants: 1, hasNetworkGrant: true });
});

test("blast radius: a resource reached twice counts once", () => {
  const g = graph([portEdge("role", "all"), portEdge("user-direct", ["p1"]), wholeSite("siteA")]);
  assert.deepEqual(blastRadius(g, "u1"), { resources: 2, sites: 1, grants: 3, hasNetworkGrant: true });
});

test("blast radius: other users and site grants are left out, a resource without a site adds none", () => {
  const g = graph([
    portEdge("role", "all", { resourceId: "r4" }), wholeSite("siteB", "u2"),
    portEdge("site-direct", "all", { subjectType: "site", subjectId: "u1", resourceId: "r3" }),
  ]);
  assert.deepEqual(blastRadius(g, "u1"), { resources: 1, sites: 0, grants: 1, hasNetworkGrant: false });
});

test("a second grant on other ports is named, but does not make this one redundant", () => {
  const ssh = portEdge("role", ["ssh"]);
  assert.deepEqual(otherGrantsCovering(graph([ssh, portEdge("user-direct", ["https"])]), ssh),
    { kinds: ["user-direct"], redundant: false });
});

test("a grant is redundant once the others together cover its ports", () => {
  const both = portEdge("role", ["ssh", "https"]);
  const g = graph([both, portEdge("user-direct", ["https"]), portEdge("type-grant", ["ssh"])]);
  assert.deepEqual(otherGrantsCovering(g, both), { kinds: ["user-direct", "type-grant"], redundant: true });
});

test("a grant on all ports is only redundant next to another grant on all ports", () => {
  const all = portEdge("role", "all");
  assert.equal(otherGrantsCovering(graph([all, portEdge("user-direct", ["ssh"])]), all).redundant, false);
  assert.equal(otherGrantsCovering(graph([all, portEdge("type-grant", "all")]), all).redundant, true);
});

test("a network grant on the resource's site covers a grant on that resource", () => {
  const ssh = portEdge("role", ["ssh"]);
  assert.deepEqual(otherGrantsCovering(graph([ssh, wholeSite("siteA")]), ssh), { kinds: ["network-grant"], redundant: true });
  assert.equal(otherGrantsCovering(graph([ssh, wholeSite("siteB"), wholeSite("siteA", "u2")]), ssh), null);
});

test("a network grant is compared with other network grants on the same site only", () => {
  const net = wholeSite("siteA");
  assert.equal(otherGrantsCovering(graph([net, portEdge("role", "all"), wholeSite("siteB")]), net), null);
  assert.deepEqual(otherGrantsCovering(graph([net, wholeSite("siteA")]), net), { kinds: ["network-grant"], redundant: true });
});

import { accessGaps } from "../src/main/resources/META-INF/resources/js/AtlasEdges.js";

const people = (...ids) => ids.map((id) => ({ id, name: id }));
const gapGraph = (users, edges) => ({
  ...graph(edges), users: people(...users),
  sites: [{ id: "siteA", name: "Madrid" }, { id: "siteB", name: "Berlin" }],
});
const roleOnSite = (siteId, subjectId, roleId) => ({ ...wholeSite(siteId, subjectId), roleId, roleName: roleId });
const ids = (list) => list.map((x) => x.id);

test("gaps: a resource is unreached only while no grant leads to it, whoever holds the grant", () => {
  const g = gapGraph(["u1"], [
    portEdge("role", ["ssh"]), // u1 → r1
    portEdge("site-direct", "all", { subjectType: "site", subjectId: "siteB", resourceId: "r4" }),
  ]);
  assert.deepEqual(ids(accessGaps(g).resources), ["r2", "r3"]);
});

test("gaps: a whole-network grant reaches every resource of its network", () => {
  assert.deepEqual(ids(accessGaps(gapGraph(["u1"], [wholeSite("siteA")])).resources), ["r3", "r4"]);
});

test("gaps: a user has none once any grant names them; a network's own grant is not a user's", () => {
  const g = gapGraph(["u1", "u2", "u3", "siteB"], [
    portEdge("role", ["ssh"]), wholeSite("siteA", "u2"),
    portEdge("site-direct", "all", { subjectType: "site", subjectId: "siteB" }),
  ]);
  assert.deepEqual(ids(accessGaps(g).users), ["u3", "siteB"]);
});

test("gaps: whole-network grants are one entry per role and network, widest first", () => {
  const g = gapGraph(["u1", "u2"], [
    roleOnSite("siteA", "u1", "ops"), roleOnSite("siteB", "u1", "all"), roleOnSite("siteB", "u2", "all"),
  ]);
  assert.deepEqual(accessGaps(g).networks, [
    { siteId: "siteB", siteName: "Berlin", roleId: "all", roleName: "all", users: 2 },
    { siteId: "siteA", siteName: "Madrid", roleId: "ops", roleName: "ops", users: 1 },
  ]);
});

test("gaps: the total counts every entry, and is zero when there is nothing to look at", () => {
  assert.equal(accessGaps(gapGraph(["u1", "u2"], [roleOnSite("siteA", "u1", "ops")])).total, 4); // r3, r4, u2, ops
  const all = ["r1", "r2", "r3", "r4"].map((resourceId) => portEdge("role", ["ssh"], { resourceId }));
  assert.equal(accessGaps(gapGraph(["u1"], all)).total, 0);
});
