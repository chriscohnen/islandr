// BR-055: after a restore the console names what the hub cannot read. The server counts by
// table and column; an admin should read what that is, also for a column nobody named yet.
import { test } from "node:test";
import assert from "node:assert/strict";
import { unreadableNames } from "../src/main/resources/META-INF/resources/js/unreadableSecrets.js";

const t = (key, vars) => key + (vars ? " " + vars.n : "");

test("the three kinds are named, device keys with their number", () => {
  assert.equal(unreadableNames({
    "peers.private_key_pem": 3,
    "oidc_providers.cert_key_pem": 1,
    "settings.google_ws_service_account_json": 1,
  }, t), "backup.unreadable_device_keys 3, backup.unreadable_entra, backup.unreadable_google");
});

test("one device key is not a plural", () => {
  assert.equal(unreadableNames({ "peers.private_key_pem": 1 }, t), "backup.unreadable_device_key");
});

test("the certificate and its prepared successor are one thing to the admin", () => {
  assert.equal(unreadableNames({ "oidc_providers.cert_key_pem": 1, "oidc_providers.next_cert_key_pem": 1 }, t), "backup.unreadable_entra");
});

test("an unknown column is shown as it is rather than left out", () => {
  assert.equal(unreadableNames({ "webhooks.secret": 2 }, t), "webhooks.secret (2)");
});

test("nothing unreadable, or an answer without the field, gives nothing to say", () => {
  assert.equal(unreadableNames({}, t), "");
  assert.equal(unreadableNames(undefined, t), "");
});
