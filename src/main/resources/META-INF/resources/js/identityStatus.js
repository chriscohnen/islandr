/**
 * What the Identity page says about a provider's credential. A Microsoft provider signs in with a
 * client secret or with a certificate, and each makes the other unnecessary, so nothing here may
 * look at the secret alone. Plain functions returning i18n keys: scripts/identity-status.test.mjs.
 */
export function secretStatusKey(p) {
  if (p.certificateInUse) return p.clientSecretSet ? "identity.secret_unused" : "identity.secret_not_needed";
  return p.clientSecretSet ? "identity.secret_set" : "identity.secret_missing";
}

/** Same rule as the server's when it enables a provider (ClientAuth.hasCredential). */
export function isConfigured(p) {
  return !!p.clientId && (!!p.clientSecretSet || !!p.certificateInUse)
    && (p.providerKey !== "microsoft" || !!p.tenantId);
}

/** The hub's one certificate exists before it is used: generate, upload, check, then change the method. */
export function certificateTitleKey(info) {
  return info.authMethod === "certificate" ? "identity.cert_active" : "identity.cert_unused";
}

/** The next step for that certificate, or null when there is none because it is in use. */
export function certificateHintKey(info, result) {
  if (info.authMethod === "certificate") return null;
  return accepted(result) ? "identity.cert_use_hint" : "identity.cert_upload_hint";
}

export function nextCertificateHintKey(result) {
  return accepted(result) ? "identity.cert_next_ready" : "identity.cert_next_hint";
}

function accepted(result) {
  return !!result && result.status === "ok";
}
