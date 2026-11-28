// node --test scripts/ring-angles.test.mjs
// No dependencies, like check-templates.mjs: node's own test runner.
import test from "node:test";
import assert from "node:assert/strict";
import { freeArcAngles } from "../src/main/resources/META-INF/resources/js/ringAngles.js";

// The dashboard's obstacles: the hub label straight down, plus one per spoke.
const HUB_LABEL = { angle: Math.PI / 2, half: 0.94 };
const spokes = (k) => Array.from({ length: k }, (_, i) => ({ angle: -Math.PI / 2 + (2 * Math.PI * i) / Math.max(k, 1), half: 0.30 }));

test("every peer gets a real angle, for 1–40 peers and 0–6 spokes", () => {
  for (let k = 0; k <= 6; k++) {
    for (let n = 1; n <= 40; n++) {
      const angles = freeArcAngles(n, [HUB_LABEL, ...spokes(k)]);
      assert.equal(angles.length, n, `${n} peers, ${k} spokes`);
      for (const a of angles) assert.ok(Number.isFinite(a), `${n} peers, ${k} spokes: ${a}`);
    }
  }
});

test("four spokes and five peers: the case seen on the dashboard", () => {
  assert.equal(freeArcAngles(5, [HUB_LABEL, ...spokes(4)]).length, 5);
});

test("no peers, no angles", () => {
  assert.deepEqual(freeArcAngles(0, [HUB_LABEL]), []);
});

test("obstacles covering the whole ring fall back to an even spread", () => {
  const angles = freeArcAngles(3, [{ angle: 0, half: Math.PI }]);
  assert.equal(angles.length, 3);
  for (const a of angles) assert.ok(Number.isFinite(a));
});

// ---- a partner's two-line label against the peers around the hub -------------------------------
import { radialPeerLabel, networkLabelRect, peerLabelRect, rectsOverlap, SPOKE_CLEARANCE, PARTNER_SPOKE_CLEARANCE }
  from "../src/main/resources/META-INF/resources/js/ringAngles.js";

const CX0 = 500, CY0 = 300, FIRST_RING0 = 150, PEER_ORBIT = 100;
const NAMES = ["laptop-lena", "iphone-tom", "macbook-ada", "tablet-ben", "server-ola", "laptop-ivo", "phone-eva"];

/** Peers placed the way the dashboard does it, around a hub with one spoke. */
function peersAround(spokeAngle, clearance, n = 7) {
  const angles = freeArcAngles(n, [HUB_LABEL, { angle: spokeAngle, half: clearance }]);
  return angles.map((angle, i) => {
    const x = CX0 + PEER_ORBIT * Math.cos(angle), y = CY0 + PEER_ORBIT * Math.sin(angle);
    const label = radialPeerLabel(angle, 11);
    return peerLabelRect(x, y, label, NAMES[i % NAMES.length], "10.8.0." + (i + 2));
  });
}

test("a partner's second label line does not run into a peer's label (7 peers, spoke at every 30°)", () => {
  for (let deg = 0; deg < 360; deg += 30) {
    const a = (deg * Math.PI) / 180;
    const net = networkLabelRect(CX0 + FIRST_RING0 * Math.cos(a), CY0 + FIRST_RING0 * Math.sin(a), "Supplier Portal", true);
    for (const r of peersAround(a, PARTNER_SPOKE_CLEARANCE)) {
      assert.equal(rectsOverlap(net, r), false, `spoke at ${deg}°: peer label ${JSON.stringify(r)} meets ${JSON.stringify(net)}`);
    }
  }
});

test("a partner needs more room than an ordinary network", () => {
  assert.ok(PARTNER_SPOKE_CLEARANCE > SPOKE_CLEARANCE);
});
