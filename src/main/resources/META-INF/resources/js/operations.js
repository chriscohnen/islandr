// ux-dashboard-operations: the sentence and the place to fix it for everything
// /api/v1/dashboard/operations can report. Texts live in i18n.js; `when` is the
// exact moment behind a relative time, for the tooltip.

const PLACES = {
  gateway_offline: (i) => ({ path: "/peers", query: { q: i.peer } }),
  edge_stale: () => "/edge-hubs",
  enforcement_unavailable: () => "/firewall",
  firewall_failed: () => "/firewall",
  firewall_drift: () => "/firewall",
  backup_failed: () => "/backup",
  backup_overdue: () => "/backup",
  console_certificate: () => ({ path: "/settings", query: { tab: "tls" } }),
  entra_certificate: () => "/identity",
};

/** One row per item: { id, text, link, to, name, time, day, when }. `now` in ms. */
export function operationRows(items, now) {
  return (items || []).filter((i) => PLACES[i.kind]).map((i) => {
    let text = "ops." + i.kind;
    if (i.kind === "gateway_offline" || i.kind === "backup_overdue") text += i.since ? "" : "_never";
    if (i.until && new Date(i.until).getTime() <= now) text += "_expired";
    return {
      id: i.kind + ":" + (i.peer || i.name || ""),
      text,
      link: "ops." + i.kind + "_link",
      to: PLACES[i.kind](i),
      name: i.name,
      time: i.since,
      day: i.until,
      when: i.since || i.until || null,
    };
  });
}
