// What a restored hub cannot read, in words (BR-055). The server counts by "table.column".
const NAMES = {
  "oidc_providers.cert_key_pem": "backup.unreadable_entra",
  "oidc_providers.next_cert_key_pem": "backup.unreadable_entra",
  "settings.google_ws_service_account_json": "backup.unreadable_google",
};

export function unreadableNames(counts, t) {
  const names = Object.entries(counts || {}).map(([column, n]) => {
    if (column === "peers.private_key_pem") return n === 1 ? t("backup.unreadable_device_key") : t("backup.unreadable_device_keys", { n });
    return NAMES[column] ? t(NAMES[column]) : `${column} (${n})`;
  });
  return [...new Set(names)].join(", ");
}
