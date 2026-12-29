// node --test scripts/operations.test.mjs
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import { operationRows } from "../src/main/resources/META-INF/resources/js/operations.js";

const read = (p) => fs.readFileSync(new URL("../" + p, import.meta.url), "utf8");
const java = read("src/main/java/de/chriscohnen/islandr/dashboard/OperationsCheck.java");
const i18n = read("src/main/resources/META-INF/resources/js/i18n.js");
const now = Date.parse("2026-12-29T12:00:00Z");
const past = "2026-12-20T12:00:00Z", future = "2027-01-10T12:00:00Z";

const kinds = [...new Set([...java.matchAll(/new Item\("([a-z_]+)"/g)].map((m) => m[1]))];
const areas = [...new Set([...java.matchAll(/checked\.add\("([a-z]+)"\)/g)].map((m) => m[1]))];
const inBoth = (key) => assert.equal(i18n.split(`"${key}":`).length - 1, 2, `${key} in English and German`);

test("everything the hub can report has a sentence and a place, in both languages", () => {
  assert.ok(kinds.length >= 9, "kinds found in the Java source");
  for (const kind of kinds) {
    for (const times of [{ since: past }, { since: null }, { until: future }, { until: past }]) {
      if (times.until && !kind.endsWith("_certificate")) continue;
      if (!times.until && kind.endsWith("_certificate")) continue;
      const rows = operationRows([{ kind, name: "Berlin", peer: "gw", ...times }], now);
      assert.equal(rows.length, 1, kind);
      assert.ok(rows[0].to);
      inBoth(rows[0].text);
      inBoth(rows[0].link);
    }
  }
});

test("every checked area has a name in both languages", () => {
  assert.ok(areas.length >= 5);
  areas.forEach((a) => inBoth("ops.area_" + a));
});

test("a gateway leads to its own line in the peer list", () => {
  const [row] = operationRows([{ kind: "gateway_offline", name: "Berlin, Lab", peer: "gw-berlin", since: past }], now);
  assert.deepEqual(row.to, { path: "/peers", query: { q: "gw-berlin" } });
  assert.equal(row.when, past);
});

test("a certificate that has ended does not say it is about to", () => {
  const text = (until) => operationRows([{ kind: "console_certificate", until }], now)[0].text;
  assert.equal(text(future), "ops.console_certificate");
  assert.equal(text(past), "ops.console_certificate_expired");
});
