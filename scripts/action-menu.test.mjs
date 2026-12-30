// node --test scripts/action-menu.test.mjs
import test from "node:test";
import assert from "node:assert/strict";
import { placeMenu, nextItem, itemStartingWith } from "../src/main/resources/META-INF/resources/js/actionMenuLogic.js";

const screen = { width: 1280, height: 800 };
const at = (right, top) => ({ left: right - 32, right, top, bottom: top + 28 });

test("opens below its button, flush with the button's right edge", () => {
  const p = placeMenu(at(1200, 100), { width: 220, height: 300 }, screen);
  assert.equal(p.left + 220, 1200);
  assert.ok(p.top >= 128 && p.top <= 136);
});

test("opens upwards in the last rows of a table, still next to the button", () => {
  const p = placeMenu(at(1200, 740), { width: 220, height: 300 }, screen);
  assert.ok(p.top + 300 <= 740 && p.top + 300 >= 730);
});

test("never leaves a narrow screen", () => {
  const p = placeMenu(at(60, 100), { width: 220, height: 300 }, { width: 320, height: 800 });
  assert.ok(p.left >= 8);
  const q = placeMenu(at(330, 100), { width: 220, height: 300 }, { width: 320, height: 800 });
  assert.ok(q.left + 220 <= 312);
});

test("on a screen too low for it, takes the roomier side and scrolls there", () => {
  const low = { width: 640, height: 260 };
  const down = placeMenu(at(600, 40), { width: 220, height: 300 }, low);
  assert.ok(down.top > 40 && down.top + down.maxHeight <= 252);
  const up = placeMenu(at(600, 200), { width: 220, height: 300 }, low);
  assert.ok(up.top >= 8 && up.top + up.maxHeight <= 200);
});

test("arrow keys go round, Home and End jump, other keys do nothing", () => {
  assert.equal(nextItem("ArrowDown", -1, 4), 0);
  assert.equal(nextItem("ArrowDown", 3, 4), 0);
  assert.equal(nextItem("ArrowUp", -1, 4), 3);
  assert.equal(nextItem("ArrowUp", 0, 4), 3);
  assert.equal(nextItem("ArrowUp", 2, 4), 1);
  assert.equal(nextItem("Home", 2, 4), 0);
  assert.equal(nextItem("End", 0, 4), 3);
  assert.equal(nextItem("a", 0, 4), null);
});

test("a letter finds the next entry that starts with it", () => {
  const labels = ["Zugang ansehen", "Passwort ändern", "Deaktivieren", "Zugang bis"];
  assert.equal(itemStartingWith("z", labels, -1), 0);
  assert.equal(itemStartingWith("z", labels, 0), 3);
  assert.equal(itemStartingWith("Z", labels, 3), 0);
  assert.equal(itemStartingWith("x", labels, 0), null);
});
