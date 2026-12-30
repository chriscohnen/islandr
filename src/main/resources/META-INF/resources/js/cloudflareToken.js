/**
 * Cloudflare's "create API token" form with the one permission DNS-01 needs
 * already chosen (Zone:DNS:Edit). The link only fills in the form; the admin
 * still creates the token there and pastes it here. Cloudflare offers no way to
 * preselect a single zone, so the hint next to the link asks for it.
 */
export function cloudflareTokenUrl(domain) {
  const name = ("Islandr " + (domain || "").trim()).trim();
  const query = {
    permissionGroupKeys: JSON.stringify([{ key: "dns", type: "edit" }]),
    accountId: "*",
    zoneId: "all",
    name,
  };
  return "https://dash.cloudflare.com/profile/api-tokens?"
    + Object.entries(query).map(([k, v]) => k + "=" + encodeURIComponent(v)).join("&");
}
