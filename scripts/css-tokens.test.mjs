// node --test scripts/css-tokens.test.mjs
// No dependencies, like check-templates.mjs: node's own test runner.
//
// A `var(--name)` nobody defines is not an error anywhere: the browser drops the declaration and
// the element shows whatever it inherits. The ring of an online gateway was invisible that way.
import test from "node:test";
import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { join, relative } from "node:path";
import { fileURLToPath } from "node:url";

const WEB = fileURLToPath(new URL("../src/main/resources/META-INF/resources", import.meta.url));
const sources = readdirSync(WEB, { recursive: true, withFileTypes: true })
  .filter((f) => f.isFile() && /\.(css|js|html)$/.test(f.name))
  .map((f) => join(f.parentPath, f.name))
  .filter((f) => /^(css|js)\/|^index\.html$/.test(relative(WEB, f)))
  .map((f) => ({ file: relative(WEB, f), text: readFileSync(f, "utf8") }));

// Defined in a stylesheet, or handed over from a component: `:style="{ '--x': … }"`, setProperty('--x', …).
const defined = new Set(sources.flatMap(({ text }) =>
  [...text.matchAll(/(--[a-z0-9-]+)["'`]?\s*:|setProperty\(\s*["'`](--[a-z0-9-]+)/g)].map((m) => m[1] ?? m[2])));

test("every CSS variable in use is defined", () => {
  assert.ok(sources.length > 30 && defined.has("--fg1"), "the sources were not found");
  const missing = sources.flatMap(({ file, text }) => text.split("\n").flatMap((line, i) =>
    [...line.matchAll(/var\(\s*(--[a-z0-9-]+)/g)].filter((m) => !defined.has(m[1])).map((m) => `${file}:${i + 1} ${m[1]}`)));
  assert.deepEqual(missing, []);
});
