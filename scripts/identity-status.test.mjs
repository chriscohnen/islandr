// node --test scripts/identity-status.test.mjs
import test from "node:test";
import assert from "node:assert/strict";
import { secretStatusKey, isConfigured, certificateTitleKey, certificateHintKey, nextCertificateHintKey }
  from "../src/main/resources/META-INF/resources/js/identityStatus.js";

const ms = (o) => ({ providerKey: "microsoft", clientId: "c", tenantId: "t", clientSecretSet: false, certificateInUse: false, ...o });

test("a hub that signs in with a certificate is not missing a secret", () => {
  assert.equal(secretStatusKey(ms({ certificateInUse: true })), "identity.secret_not_needed");
  assert.equal(secretStatusKey(ms({ certificateInUse: true, clientSecretSet: true })), "identity.secret_unused");
  assert.equal(secretStatusKey(ms({ clientSecretSet: true })), "identity.secret_set");
  assert.equal(secretStatusKey(ms()), "identity.secret_missing");
});

test("a provider is set up with a secret or, for Microsoft, a certificate in use", () => {
  assert.equal(isConfigured(ms({ clientSecretSet: true })), true);
  assert.equal(isConfigured(ms({ certificateInUse: true })), true);
  assert.equal(isConfigured(ms()), false);
  assert.equal(isConfigured(ms({ certificateInUse: true, tenantId: null })), false);
  assert.equal(isConfigured(ms({ certificateInUse: true, clientId: null })), false);
  assert.equal(isConfigured({ providerKey: "google", clientId: "c", clientSecretSet: true }), true);
  assert.equal(isConfigured({}), false);
});

test("a certificate is called in use only when the hub signs in with it", () => {
  assert.equal(certificateTitleKey({ authMethod: "certificate" }), "identity.cert_active");
  assert.equal(certificateTitleKey({ authMethod: "secret" }), "identity.cert_unused");
});

test("the certificate in use needs no upload, a fresh one does until Microsoft accepts it", () => {
  assert.equal(certificateHintKey({ authMethod: "certificate" }, null), null);
  assert.equal(certificateHintKey({ authMethod: "secret" }, null), "identity.cert_upload_hint");
  assert.equal(certificateHintKey({ authMethod: "secret" }, { status: "failed" }), "identity.cert_upload_hint");
  assert.equal(certificateHintKey({ authMethod: "secret" }, { status: "ok" }), "identity.cert_use_hint");
});

test("the replacement is to be uploaded until Microsoft accepts it, then to be switched to", () => {
  assert.equal(nextCertificateHintKey(null), "identity.cert_next_hint");
  assert.equal(nextCertificateHintKey({ status: "skipped" }), "identity.cert_next_hint");
  assert.equal(nextCertificateHintKey({ status: "ok" }), "identity.cert_next_ready");
});
