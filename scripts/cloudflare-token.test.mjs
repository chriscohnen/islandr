// node --test scripts/cloudflare-token.test.mjs
import test from "node:test";
import assert from "node:assert/strict";
import { cloudflareTokenUrl } from "../src/main/resources/META-INF/resources/js/cloudflareToken.js";

test("asks for editing DNS and nothing else", () => {
  const url = new URL(cloudflareTokenUrl("vpn.example.com"));
  assert.equal(url.origin + url.pathname, "https://dash.cloudflare.com/profile/api-tokens");
  // Cloudflare drops an entry it does not know without a word, so the spelling matters:
  // developers.cloudflare.com/fundamentals/api/how-to/account-owned-token-template/
  assert.deepEqual(JSON.parse(url.searchParams.get("permissionGroupKeys")), [{ key: "dns", type: "edit" }]);
  assert.equal(url.searchParams.get("accountId"), "*");
  assert.equal(url.searchParams.get("zoneId"), "all");
  assert.equal(url.searchParams.get("name"), "Islandr vpn.example.com");
});

test("works before a domain is entered, and a strange one adds no parameter", () => {
  assert.equal(new URL(cloudflareTokenUrl("  ")).searchParams.get("name"), "Islandr");
  const url = new URL(cloudflareTokenUrl('a&permissionGroupKeys=[]#"x'));
  assert.equal(url.searchParams.getAll("permissionGroupKeys").length, 1);
  assert.equal(url.hash, "");
});

test("spaces are %20 as in Cloudflare's own examples, not +", () => {
  assert.ok(!cloudflareTokenUrl("vpn.example.com").includes("+"));
});
