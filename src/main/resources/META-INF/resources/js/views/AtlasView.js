import { defineComponent } from "vue";
import { t, locale } from "/js/i18n.js";
import AtlasDiagram, { edgeKey } from "/js/AtlasDiagram.js";
import { accessGaps, blastRadius, otherGrantsCovering } from "/js/AtlasEdges.js";
import { Icon } from "/js/Icons.js";
import { onEscape } from "/js/keyboard.js";

const GRANTS_PAGE_SIZE = 20;

// Mirrors AtlasDiagram.js's edgeColor(kind) exactly — kept in sync by hand
// since it's five CSS var strings, not worth sharing a module for. Order
// here is the legend's display order, not load-bearing elsewhere.
const EDGE_KIND_LEGEND = [
  { kind: "role", color: "var(--accent)", labelKey: "atlas.legend_kind_role" },
  { kind: "type-grant", color: "var(--success-solid)", labelKey: "atlas.legend_kind_type_grant" },
  { kind: "user-direct", color: "var(--info-solid)", labelKey: "atlas.mode_direct" },
  { kind: "site-direct", color: "var(--warning-solid)", labelKey: "atlas.mode_direct_site" },
  { kind: "network-grant", color: "var(--danger-solid)", labelKey: "atlas.legend_kind_network_grant" },
];

export default defineComponent({
  name: "AtlasView",
  components: { AtlasDiagram, Icon },
  data() {
    return {
      graph: null,
      loading: false,
      error: null,
      tool: "grant",
      // Row under the pointer in the grants table — handed to the diagram so
      // the matching edge stands out. Cleared on leave; no click, no state.
      rowHoverKey: null,
      selectedRoleId: "", // "" = direct user-grant mode
      selectedUserId: null, // focused user (click-select in direct mode) — only their edges render
      selectedResourceId: null, // focused resource (click-select) — only edges reaching it render
      selectedSiteId: null, // focused site circle (click-select) — only that site's own grants (site-direct/network-grant) render
      selectedPeerId: null, // focused site-gateway peer (ADR-0025 diagnostics target) — no edge filtering
      lang: locale.current,
      grantDialog: null, // { subjectType, subjectId, resourceId, subjectName, resourceName, kind, allPorts, portIds, ports }
      grantSaving: false,
      networkGrantDialog: null, // { siteId, siteName, userName, roleId }
      networkGrantSaving: false,
      revokeConfirm: null, // { edge, userName, resourceName, roleLabel }
      revokeSaving: false,
      // Inclusive type filter, same semantics as the topology map's type
      // chips: empty set = show everything; a non-empty set shows only the
      // types in it (and, for edges, only what still touches a shown node).
      activeTypes: new Set(),
      // User filter is by role, not a per-user chip list — a chip per user
      // doesn't scale once a tenant has dozens of them. "" = show everyone.
      userFilterRoleId: "",
      grantsPage: 1,
      grantsSearch: "",
      userSearchQuery: "",
      userSearchOpen: false,
      userSearchIndex: -1,
      grantsSortKey: "userName",
      grantsSortDir: 1, // 1 = asc, -1 = desc
      // Network diagnostics (ADR-0025): availability is fetched once so the
      // action can gray itself out instead of offering a probe that will just
      // fail; diagModal holds the live state of one open probe dialog.
      diagAvailability: null,
      edgeDetail: null, // { edge, userName, resourceName, chainLabel, portsLabel, redundant, othersLabel }
      gapsOpen: false, // "Review" panel: resources and users without a grant, whole-network grants
      diagModal: null, // { targetKind: "resource"|"peer", targetId, targetName, path, ping, pingLoading, pingError, tracepath, traceLoading, traceError }
      // Which mobile/roaming user currently has a connected client peer
      // (ADR-0025 follow-up: connected peers are pingable too, and Atlas
      // previously gave no visual way to tell who's actually online).
      // From GET /api/v1/peers/live: userId -> all of that user's currently
      // connected peers, newest handshake first. A user with two devices
      // connected (e.g. laptop + phone) still shows as a single dot on the
      // diagram — the dot means "this user is online", not "this device is"
      // — but every connected device of theirs must stay individually
      // pingable, so the full list is kept, not just the most recent one.
      connectedPeersByUserId: {},
      // Site-gateway (type=site) live peers, keyed by peer id — same
      // /api/v1/peers/live snapshot as connectedPeersByUserId above, just the
      // entries loadConnectedPeers used to skip. Drives the gateway diamond's
      // hover card and online dot in AtlasDiagram (issue: "hover cards for
      // site peers are still missing").
      gatewayLiveByPeerId: {},
    };
  },
  computed: {
    _lang() { return locale.current; },
    edgeKindLegend() {
      void this.lang;
      return EDGE_KIND_LEGEND.map((e) => ({ ...e, label: t(e.labelKey) }));
    },
    // The role the network-grant dialog currently names, and how many people
    // it would reach: a network grant opens the whole network to every member.
    networkGrantRole() {
      const d = this.networkGrantDialog;
      if (!d || !d.roleId) return null;
      return (this.graph.roles || []).find((r) => r.id === d.roleId) || null;
    },
    networkGrantExists() {
      const d = this.networkGrantDialog;
      return !!(d && d.roleId && this.graph.edges.some((e) =>
          e.kind === "network-grant" && e.siteId === d.siteId && e.roleId === d.roleId));
    },
    grantModeLabel() {
      void this.lang;
      if (!this.selectedRoleId) return t("atlas.mode_direct");
      const role = (this.graph && this.graph.roles || []).find((r) => r.id === this.selectedRoleId);
      return t("atlas.mode_role", { role: role ? role.name : this.selectedRoleId });
    },
    highlightedUserIds() {
      if (!this.selectedRoleId || !this.graph) return [];
      const ids = new Set();
      for (const e of this.graph.edges) {
        if (e.kind === "role" && e.roleId === this.selectedRoleId) ids.add(e.subjectId);
      }
      return Array.from(ids);
    },
    focusedUserName() {
      if (!this.selectedUserId || !this.graph) return "";
      const u = this.graph.users.find((u) => u.id === this.selectedUserId);
      return u ? u.name : this.selectedUserId;
    },
    focusedResourceName() {
      if (!this.selectedResourceId || !this.graph) return "";
      const r = this.graph.resources.find((r) => r.id === this.selectedResourceId);
      return r ? r.name : this.selectedResourceId;
    },
    focusedSiteName() {
      if (!this.selectedSiteId || !this.graph) return "";
      const s = (this.graph.sites || []).find((s) => s.id === this.selectedSiteId);
      return s ? s.name : this.selectedSiteId;
    },
    focusedPeerName() {
      if (!this.selectedPeerId) return "";
      return (this._lastPeerClick && this._lastPeerClick.peerId === this.selectedPeerId)
          ? this._lastPeerClick.peerName : this.selectedPeerId;
    },
    // The focused user's currently-connected client peers, if any — the
    // diagnostics targets when pinging a mobile/roaming user (each peer's
    // own tunnel IP, same PeerResource endpoints the site-gateway diamond
    // already uses, just for a client device instead of a site). Newest
    // handshake first; every entry is individually pingable, not just [0].
    selectedUserConnectedPeers() {
      if (!this.selectedUserId) return [];
      return this.connectedPeersByUserId[this.selectedUserId] || [];
    },
    focusLabel() {
      if (this.selectedUserId) return t("atlas.focus_user", { user: this.focusedUserName || " " });
      if (this.selectedResourceId) return t("atlas.focus_resource", { resource: this.focusedResourceName || " " });
      if (this.selectedSiteId) return t("atlas.focus_site", { site: this.focusedSiteName || " " });
      if (this.selectedPeerId) return t("atlas.focus_peer", { peer: this.focusedPeerName || " " });
      return "";
    },
    blastRadius() {
      if (!this.selectedUserId || !this.graph) return null;
      return blastRadius(this.graph, this.selectedUserId);
    },
    // Nothing to draw without users and resources, so nothing to review either.
    accessGaps() {
      if (!this.graph || this.graph.users.length === 0 || this.graph.resources.length === 0) return null;
      return accessGaps(this.graph);
    },
    gapSections() {
      void this.lang;
      const gaps = this.accessGaps;
      if (!gaps) return [];
      return [
        {
          key: "resources", title: t("atlas.gaps_resources"), hint: t("atlas.gaps_resources_hint"),
          items: gaps.resources.map((r) => ({
            key: r.id, icon: "resources", name: r.name, detail: r.siteName,
            active: this.selectedResourceId === r.id, focus: { selectedResourceId: r.id },
          })),
        },
        {
          key: "users", title: t("atlas.gaps_users"), hint: t("atlas.gaps_users_hint"),
          items: gaps.users.map((u) => ({
            key: u.id, icon: "identity", name: u.name, detail: u.email,
            active: this.selectedUserId === u.id, focus: { selectedUserId: u.id },
          })),
        },
        {
          key: "networks", title: t("atlas.gaps_networks"), hint: t("atlas.gaps_networks_hint"),
          items: gaps.networks.map((n) => ({
            key: n.siteId + "|" + n.roleId, icon: "networks", name: n.siteName,
            detail: t(n.users === 1 ? "atlas.gaps_network_one" : "atlas.gaps_network_many", { role: n.roleName, n: n.users }),
            active: this.selectedSiteId === n.siteId, focus: { selectedSiteId: n.siteId },
          })),
        },
      ].filter((section) => section.items.length > 0);
    },
    // Drives the probed-path overlay on the diagram (ADR-0025 §5): the label
    // shown at the last segment's midpoint and whether it's drawn green or
    // red. Based on the ping result specifically — ping always runs first
    // when the dialog opens, so it's the one result guaranteed to exist as
    // soon as there's a path to draw at all.
    probeLabel() {
      const ping = this.diagModal && this.diagModal.ping;
      if (!ping) return "";
      return ping.reachable
          ? t("atlas.diagnostics_overlay_ms", { ms: ping.avgMs })
          : t("atlas.diagnostics_overlay_loss", { loss: ping.lossPercent });
    },
    probeReachable() {
      const ping = this.diagModal && this.diagModal.ping;
      return ping ? !!ping.reachable : true;
    },
    // True while the overlay is showing the client-synthesized path (below)
    // and no ping result has landed yet — drives a neutral/dashed "testing…"
    // stroke instead of jumping straight to the green "reachable" color
    // before anything has actually been measured.
    probePending() {
      return !!(this.diagModal && this.diagModal.pingLoading && !this.diagModal.ping);
    },
    stats() {
      if (!this.graph) return { sites: 0, devices: 0, users: 0, grants: 0 };
      return {
        sites: (this.graph.sites || []).length,
        devices: this.graph.resources.length,
        users: this.graph.users.length,
        grants: this.graph.edges.length,
      };
    },
    resourceTypeLabels() {
      void this.lang;
      return {
        computer: t("resources.type_computer"),
        router: t("resources.type_router"),
        accesspoint: t("resources.type_accesspoint"),
        printer: t("resources.type_printer"),
        nas: t("resources.type_nas"),
        camera: t("resources.type_camera"),
        iot: t("resources.type_iot"),
        "virt-host": t("resources.type_virt"),
        rackserver: t("resources.type_rackserver"),
        kvm: t("resources.type_kvm"),
        management: t("resources.type_mgmt"),
        other: t("resources.type_other"),
      };
    },
    // Every resource type actually present in the graph, with a count —
    // same shape the topology map's type-filter chips use — so the filter
    // never offers a type with nothing behind it.
    resourceTypes() {
      if (!this.graph) return [];
      const counts = new Map();
      for (const r of this.graph.resources) counts.set(r.type, (counts.get(r.type) || 0) + 1);
      return Array.from(counts.entries())
          .map(([key, count]) => ({ key, count, label: this.resourceTypeLabels[key] || key }))
          .sort((a, b) => a.label.localeCompare(b.label));
    },
    // memberUserIds comes straight from the backend's role-membership
    // resolution (same rule used for grant fan-out) — true membership, not
    // "has a grant via this role", which would miss a role with no grant yet.
    activeUserIds() {
      if (!this.userFilterRoleId || !this.graph) return [];
      const role = this.graph.roles.find((r) => r.id === this.userFilterRoleId);
      return role ? role.memberUserIds : [];
    },
    filtersActive() {
      return this.activeTypes.size > 0 || this.userFilterRoleId !== "";
    },
    userSearchResults() {
      if (!this.graph || !this.userSearchQuery.trim()) return [];
      const q = this.userSearchQuery.trim().toLowerCase();
      return this.graph.users.filter((u) =>
          u.name.toLowerCase().includes(q) || (u.email && u.email.toLowerCase().includes(q))
      ).slice(0, 8);
    },
    // Same type/user-role filters as the diagram above, so the table below
    // it never contradicts what's currently shown on the graph. Also mirrors
    // the diagram's click-to-focus state (selectedUserId/selectedResourceId)
    // — clicking a peer on the graph is a strong "show me just this one"
    // signal, and the table previously ignored it entirely, still listing
    // every grant in the system underneath a graph now showing just one.
    grantsForTable() {
      if (!this.graph) return [];
      const usersById = Object.fromEntries(this.graph.users.map((u) => [u.id, u]));
      const sitesById = Object.fromEntries((this.graph.sites || []).map((s) => [s.id, s]));
      const resById = Object.fromEntries(this.graph.resources.map((r) => [r.id, r]));
      const typeActive = this.activeTypes.size > 0;
      // The user-role filter narrows which users' edges show — it has no
      // meaning for a site subject, so a site-direct edge is never excluded
      // by it (only the type filter applies to those).
      const userSet = this.activeUserIds.length > 0 ? new Set(this.activeUserIds) : null;
      return this.graph.edges
          .filter((e) => {
            // A network-grant edge has no resourceId at all — it isn't
            // scoped to a resource type, so the type filter simply doesn't
            // apply to it (same reasoning that would exempt any other
            // whole-network row from a per-type filter).
            if (typeActive && e.kind !== "network-grant") {
              const res = resById[e.resourceId];
              if (!res || !this.activeTypes.has(res.type)) return false;
            }
            if (userSet && e.subjectType === "user" && !userSet.has(e.subjectId)) return false;
            // Click-to-focus, same rule the diagram's own edgeLines() applies:
            // a selected user narrows to only their edges (and, for a
            // network-grant edge specifically, only shows it while its own
            // granted user is the one selected — never unconditionally);
            // a selected resource narrows to only edges reaching it.
            if (this.selectedUserId) {
              if (!(e.subjectType === "user" && e.subjectId === this.selectedUserId)) return false;
            } else if (this.selectedResourceId) {
              if (e.resourceId !== this.selectedResourceId) return false;
            } else if (this.selectedSiteId) {
              // Mirrors the diagram's own edgeLines(): a focused site shows
              // only grants that name the site itself, not its resources —
              // site-direct grants it makes, and network-grants it receives.
              if (!((e.subjectType === "site" && e.subjectId === this.selectedSiteId) ||
                    (e.kind === "network-grant" && e.siteId === this.selectedSiteId))) return false;
            }
            return true;
          })
          .map((e) => {
            const subjectName = e.subjectType === "site"
                ? t("atlas.subject_site", { site: (sitesById[e.subjectId] || {}).name || e.subjectId })
                : (usersById[e.subjectId] || {}).name || e.subjectId;
            // A network-grant edge targets a whole site (via siteId), not a
            // single resource (resourceId is always null for this kind) —
            // show the site's name with a "whole network" label instead of
            // an empty cell.
            const resourceName = e.kind === "network-grant"
                ? t("atlas.resource_whole_network", { site: (sitesById[e.siteId] || {}).name || e.siteId })
                : (resById[e.resourceId] || {}).name || e.resourceId;
            return {
              // resourceId is null for every network-grant edge, so siteId
              // must be part of the key too — otherwise one user holding
              // network grants on two different sites via the same role
              // would produce two rows with an identical key.
              key: edgeKey(e),
              kind: e.kind,
              kindLabel: (EDGE_KIND_LEGEND.find((k) => k.kind === e.kind) || {}).labelKey
                  ? t(EDGE_KIND_LEGEND.find((k) => k.kind === e.kind).labelKey) : e.kind,
              userName: subjectName,
              resourceName,
              roleName: e.kind === "user-direct" ? t("atlas.mode_direct")
                  : e.kind === "site-direct" ? t("atlas.mode_direct_site")
                  : e.roleName,
              portsLabel: e.allPorts ? t("acl.picker_all") : e.portLabels.join(", "),
            };
          });
    },
    sortedGrantsForTable() {
      const k = this.grantsSortKey;
      const d = this.grantsSortDir;
      // Quick search over what the table shows: kind, subject, role, target, ports.
      const q = this.grantsSearch.trim().toLowerCase();
      const list = this.grantsForTable.filter((r) => !q
        || [r.kindLabel, r.userName, r.roleName, r.resourceName, r.portsLabel]
            .some((v) => String(v || "").toLowerCase().includes(q)));
      list.sort((a, b) => d * String(a[k] || "").localeCompare(String(b[k] || ""), undefined, { numeric: true }));
      return list;
    },
    grantsPageCount() {
      return Math.max(1, Math.ceil(this.sortedGrantsForTable.length / GRANTS_PAGE_SIZE));
    },
    grantsPageClamped() {
      return Math.min(this.grantsPage, this.grantsPageCount);
    },
    pagedGrantsForTable() {
      const start = (this.grantsPageClamped - 1) * GRANTS_PAGE_SIZE;
      return this.sortedGrantsForTable.slice(start, start + GRANTS_PAGE_SIZE);
    },
    grantsPageInfo() {
      return t("atlas.grants_page_info", { page: this.grantsPageClamped, total: this.grantsPageCount });
    },
  },
  watch: {
    // The open edge panel describes one grant of the loaded graph — a reload or
    // a switch to the revoke tool would leave it showing something stale.
    graph() { this.closeEdgeDetail(); },
    tool() { this.closeEdgeDetail(); },
    // Picking a role from the dropdown shifts intent to role-mode — drop any
    // active user focus so the two selection concepts never coexist visibly.
    selectedRoleId(newVal) {
      if (newVal) { this.selectedUserId = null; this.selectedResourceId = null; this.selectedSiteId = null; }
    },
    // A changed filter can shrink the result set below the current page —
    // back to page 1 rather than landing on an empty page.
    activeTypes() { this.grantsPage = 1; },
    grantsSearch() { this.grantsPage = 1; },
    userFilterRoleId() { this.grantsPage = 1; },
  },
  async mounted() {
    await this.load();
    this.loadDiagAvailability();
    this.loadConnectedPeers();
    this._offEscape = onEscape(() => {
      if (this.diagModal) this.closeDiagnostics();
      else if (this.edgeDetail) this.closeEdgeDetail();
      else if (this.grantDialog) this.cancelGrantDialog();
      else if (this.networkGrantDialog) this.cancelNetworkGrantDialog();
      else if (this.revokeConfirm) this.cancelRevokeConfirm();
      else if (this.gapsOpen) this.gapsOpen = false;
      else if (this.selectedUserId || this.selectedResourceId || this.selectedSiteId || this.selectedPeerId) this.clearFocus();
    });
  },
  beforeUnmount() {
    if (this._offEscape) this._offEscape();
  },
  methods: {
    t(key, vars) { return t(key, vars); },

    // Same color per grant kind as the diagram's edges (EDGE_KIND_LEGEND
    // mirrors AtlasDiagram.js's edgeColor) — used for the grants table's
    // row accent so the table reads with the same color coding as the map.
    kindColor(kind) {
      const entry = EDGE_KIND_LEGEND.find((e) => e.kind === kind);
      return entry ? entry.color : "var(--accent)";
    },
    grantsSortBy(key) {
      if (this.grantsSortKey === key) this.grantsSortDir *= -1;
      else { this.grantsSortKey = key; this.grantsSortDir = 1; }
    },
    grantsSortIcon(key) {
      if (this.grantsSortKey !== key) return "↕";
      return this.grantsSortDir === 1 ? "↑" : "↓";
    },

    // Clicking a user node: while a role is active, clicking someone who
    // does NOT hold that role switches the whole toolbar to direct mode and
    // focuses them (an admin trying to drag from a non-member gets redirected
    // to the mode that actually applies to that person). While already in
    // direct mode, a click simply toggles focus on that one user.
    onUserClick(userId) {
      if (this.selectedRoleId) {
        if (!this.highlightedUserIds.includes(userId)) {
          this.selectedRoleId = "";
          this.selectedResourceId = null;
          this.selectedSiteId = null;
          this.selectedPeerId = null;
          this.selectedUserId = userId;
        }
        return;
      }
      this.selectedResourceId = null;
      this.selectedSiteId = null;
      this.selectedPeerId = null;
      this.selectedUserId = this.selectedUserId === userId ? null : userId;
    },

    // Clicking a resource focuses it the same way a user click does, just
    // the mirror direction: show who/what can reach this one resource
    // instead of what this one user can reach. Mutually exclusive with role
    // filtering and user focus — a resource focus replaces both.
    onResourceClick(resourceId) {
      this.selectedRoleId = "";
      this.selectedUserId = null;
      this.selectedSiteId = null;
      this.selectedPeerId = null;
      this.selectedResourceId = this.selectedResourceId === resourceId ? null : resourceId;
    },

    // Clicking a site circle focuses the site itself, not a resource inside
    // it — shows only that site's own grants (site-direct grants it makes,
    // network-grants it receives), the two ways a site participates in the
    // grant graph as a whole rather than through one of its resources.
    onSiteClick(siteId) {
      this.selectedRoleId = "";
      this.selectedUserId = null;
      this.selectedResourceId = null;
      this.selectedPeerId = null;
      this.selectedSiteId = this.selectedSiteId === siteId ? null : siteId;
    },

    // Clicking a site's gateway diamond (ADR-0025) — only fires when the
    // site actually has a gateway peer (AtlasDiagram no-ops otherwise).
    // Its own focus mode, mutually exclusive with user/resource focus but
    // deliberately NOT touching the role picker or edge filtering — picking
    // a peer to ping is not a grant-graph question.
    onPeerClick({ peerId, peerName, siteName }) {
      this.selectedUserId = null;
      this.selectedResourceId = null;
      this.selectedSiteId = null;
      this.selectedPeerId = this.selectedPeerId === peerId ? null : peerId;
      this._lastPeerClick = { peerId, peerName, siteName };
    },

    clearFocus() {
      this.selectedUserId = null;
      this.selectedResourceId = null;
      this.selectedSiteId = null;
      this.selectedPeerId = null;
    },

    // From the review list: always select, never toggle, and drop filters that
    // would keep the chosen node out of the picture.
    focusFromGaps(focus) {
      this.clearAllFilters();
      this.selectedRoleId = "";
      this.clearFocus();
      Object.assign(this, focus);
    },
    toggleGaps() {
      this.gapsOpen = !this.gapsOpen;
      if (this.gapsOpen) { this.closeEdgeDetail(); this.closeDiagnostics(); }
    },

    onEdgeClick(edge) {
      const user = edge.subjectType === "user"
          ? this.graph.users.find((u) => u.id === edge.subjectId)
          : (this.graph.sites || []).find((s) => s.id === edge.subjectId);
      const userName = edge.subjectType === "site"
          ? t("atlas.subject_site", { site: user ? user.name : edge.subjectId })
          : (user ? user.name : edge.subjectId);
      let resourceName;
      if (edge.kind === "network-grant") {
        const site = (this.graph.sites || []).find((s) => s.id === edge.siteId);
        resourceName = t("atlas.resource_whole_network", { site: site ? site.name : edge.siteId });
      } else {
        const res = this.graph.resources.find((r) => r.id === edge.resourceId);
        resourceName = res ? res.name : edge.resourceId;
      }
      let chainLabel;
      if (edge.kind === "role") chainLabel = t("atlas.edge_detail_via_role", { role: edge.roleName });
      else if (edge.kind === "type-grant") chainLabel = t("atlas.edge_detail_via_type", { role: edge.roleName });
      else if (edge.kind === "user-direct") chainLabel = t("atlas.edge_detail_direct");
      else if (edge.kind === "site-direct") chainLabel = t("atlas.edge_detail_site_direct");
      else if (edge.kind === "network-grant") chainLabel = t("atlas.edge_detail_network", { role: edge.roleName });
      else chainLabel = edge.kind;
      const portsLabel = edge.allPorts ? t("atlas.edge_detail_all_ports") : (edge.portLabels || []).join(", ");
      const others = otherGrantsCovering(this.graph, edge);
      this.edgeDetail = {
        edge, userName, resourceName, chainLabel, portsLabel,
        redundant: !!others && others.redundant,
        othersLabel: others && t(others.redundant ? "atlas.edge_detail_redundant" : "atlas.edge_detail_other_ports",
            { kinds: others.kinds.map((k) => this.edgeKindLabel(k)).join(", ") }),
      };
    },

    edgeKindLabel(kind) {
      const entry = EDGE_KIND_LEGEND.find((k) => k.kind === kind);
      return entry ? t(entry.labelKey) : kind;
    },

    closeEdgeDetail() {
      this.edgeDetail = null;
    },

    toggleTypeFilter(type) {
      const next = new Set(this.activeTypes);
      if (next.has(type)) next.delete(type); else next.add(type);
      this.activeTypes = next;
    },
    clearTypeFilter() {
      this.activeTypes = new Set();
    },
    clearAllFilters() {
      this.activeTypes = new Set();
      this.userFilterRoleId = "";
    },
    onUserSearchInput() {
      this.userSearchOpen = this.userSearchQuery.trim().length > 0;
      this.userSearchIndex = -1;
    },
    onUserSearchKeydown(e) {
      if (e.key === "Escape") { this.clearUserSearch(); e.stopPropagation(); return; }
      const results = this.userSearchResults;
      if (e.key === "ArrowDown") { e.preventDefault(); this.userSearchIndex = Math.min(this.userSearchIndex + 1, results.length - 1); }
      else if (e.key === "ArrowUp") { e.preventDefault(); this.userSearchIndex = Math.max(this.userSearchIndex - 1, 0); }
      else if (e.key === "Enter" && this.userSearchIndex >= 0 && results[this.userSearchIndex]) {
        e.preventDefault(); this.selectUserFromSearch(results[this.userSearchIndex]);
      }
    },
    selectUserFromSearch(user) {
      if (this.selectedRoleId) this.selectedRoleId = "";
      this.selectedResourceId = null;
      this.selectedSiteId = null;
      this.selectedPeerId = null;
      this.selectedUserId = user.id;
      this.userSearchQuery = "";
      this.userSearchOpen = false;
      this.userSearchIndex = -1;
    },
    clearUserSearch() {
      this.userSearchQuery = "";
      this.userSearchOpen = false;
      this.userSearchIndex = -1;
    },
    onUserSearchBlur() {
      setTimeout(() => { this.userSearchOpen = false; }, 150);
    },

    grantsPrevPage() {
      if (this.grantsPageClamped > 1) this.grantsPage = this.grantsPageClamped - 1;
    },
    grantsNextPage() {
      if (this.grantsPageClamped < this.grantsPageCount) this.grantsPage = this.grantsPageClamped + 1;
    },

    async load() {
      this.loading = true;
      this.error = null;
      try {
        const res = await fetch("/api/v1/acl/atlas");
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.graph = await res.json();
      } catch (e) {
        this.error = t("atlas.error_load", { error: e.message });
      } finally {
        this.loading = false;
      }
    },

    async onDragGrant({ subjectType, subjectId, resourceId }) {
      const resource = this.graph.resources.find((r) => r.id === resourceId);
      if (!resource) return;
      // A site drag always creates a direct site-grant — sites don't hold
      // roles in this design, so there's no role-mode equivalent for them
      // the way a user drag has (role vs. direct, depending on selectedRoleId).
      if (subjectType === "site") {
        const site = (this.graph.sites || []).find((s) => s.id === subjectId);
        if (!site) return;
        const existingFull = this.graph.edges.some((e) =>
            e.subjectType === "site" && e.subjectId === subjectId && e.resourceId === resourceId
                && e.allPorts && e.kind === "site-direct");
        if (existingFull) {
          this.error = t("atlas.grant_already_full", { user: site.name, resource: resource.name });
          return;
        }
        let ports = [];
        try {
          const res = await fetch("/api/v1/resources/" + resourceId);
          if (res.ok) { const full = await res.json(); ports = full.ports || []; }
        } catch { /* dialog still opens, port list just stays empty */ }
        this.grantDialog = {
          subjectType: "site", subjectId, resourceId,
          subjectName: site.name, resourceName: resource.name,
          kind: "site-direct", allPorts: true, portIds: [], ports,
        };
        return;
      }

      const user = this.graph.users.find((u) => u.id === subjectId);
      if (!user) return;
      const kind = this.selectedRoleId ? "role" : "user-direct";
      const existingFull = this.graph.edges.some((e) =>
          e.subjectType === "user" && e.subjectId === subjectId && e.resourceId === resourceId && e.allPorts &&
          (kind === "role" ? (e.kind === "role" && e.roleId === this.selectedRoleId) : e.kind === "user-direct"));
      if (existingFull) {
        this.error = t("atlas.grant_already_full", { user: user.name, resource: resource.name });
        return;
      }
      let ports = [];
      try {
        const res = await fetch("/api/v1/resources/" + resourceId);
        if (res.ok) {
          const full = await res.json();
          ports = full.ports || [];
        }
      } catch { /* dialog still opens, port list just stays empty */ }
      this.grantDialog = {
        subjectType: "user", subjectId, resourceId,
        subjectName: user.name,
        resourceName: resource.name,
        kind,
        allPorts: true,
        portIds: [],
        ports,
      };
    },

    // A user dragged onto a whole network. A whole-network grant belongs to a
    // role (ADR-0029). With the role picker set, that role is it; without, the
    // dialog asks for one, pre-filled when the user is in exactly one role.
    onDragGrantNetwork({ subjectId, siteId }) {
      const site = (this.graph.sites || []).find((s) => s.id === siteId);
      if (!site) return;
      const user = (this.graph.users || []).find((u) => u.id === subjectId);
      let roleId = this.selectedRoleId;
      if (!roleId) {
        const own = (this.graph.roles || []).filter((r) => (r.memberUserIds || []).includes(subjectId));
        roleId = own.length === 1 ? own[0].id : "";
      }
      this.networkGrantDialog = { siteId, siteName: site.name, userName: user ? user.name : subjectId, roleId };
    },

    cancelNetworkGrantDialog() {
      this.networkGrantDialog = null;
    },

    async confirmNetworkGrantDialog() {
      const d = this.networkGrantDialog;
      if (!d || !d.roleId || this.networkGrantExists) return;
      this.networkGrantSaving = true;
      this.error = null;
      try {
        const res = await fetch("/api/v1/acl/network-grants", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ roleId: d.roleId, siteId: d.siteId }),
        });
        if (!res.ok) {
          const errBody = await res.text();
          throw new Error("HTTP " + res.status + (errBody ? " — " + errBody.slice(0, 200) : ""));
        }
        this.networkGrantDialog = null;
        await this.load();
      } catch (e) {
        this.error = t("atlas.error_grant", { error: e.message });
      } finally {
        this.networkGrantSaving = false;
      }
    },

    cancelGrantDialog() {
      this.grantDialog = null;
    },

    async confirmGrantDialog() {
      if (!this.grantDialog) return;
      this.grantSaving = true;
      this.error = null;
      try {
        const d = this.grantDialog;
        const url = d.kind === "role" ? "/api/v1/acl/matrix"
            : d.kind === "site-direct" ? "/api/v1/acl/site-grants"
            : "/api/v1/acl/user-grants";
        const body = d.kind === "role"
            ? { grants: [{ roleId: this.selectedRoleId, resourceId: d.resourceId, allPorts: d.allPorts, portIds: d.allPorts ? [] : d.portIds }] }
            : d.kind === "site-direct"
            ? { siteId: d.subjectId, resourceId: d.resourceId, allPorts: d.allPorts, portIds: d.allPorts ? [] : d.portIds }
            : { userId: d.subjectId, resourceId: d.resourceId, allPorts: d.allPorts, portIds: d.allPorts ? [] : d.portIds };
        const res = await fetch(url, {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify(body),
        });
        if (!res.ok) {
          const errBody = await res.text();
          throw new Error("HTTP " + res.status + (errBody ? " — " + errBody.slice(0, 200) : ""));
        }
        this.grantDialog = null;
        await this.load();
      } catch (e) {
        this.error = t("atlas.error_grant", { error: e.message });
      } finally {
        this.grantSaving = false;
      }
    },

    onRevokeEdge(edge) {
      const resource = this.graph.resources.find((r) => r.id === edge.resourceId);
      const resourceName = resource ? resource.name : edge.resourceId;
      let subjectName;
      if (edge.subjectType === "site") {
        const site = (this.graph.sites || []).find((s) => s.id === edge.subjectId);
        subjectName = t("atlas.subject_site", { site: site ? site.name : edge.subjectId });
      } else {
        const user = this.graph.users.find((u) => u.id === edge.subjectId);
        subjectName = user ? user.name : edge.subjectId;
      }
      if (edge.kind === "type-grant") {
        this.openTypeGrantRevokeConfirm(edge, resource, subjectName);
        return;
      }
      if (edge.kind === "network-grant") {
        this.openNetworkGrantRevokeConfirm(edge, subjectName);
        return;
      }
      const roleLabel = edge.kind === "role" ? edge.roleName
          : edge.kind === "site-direct" ? t("atlas.mode_direct_site")
          : t("atlas.mode_direct");
      this.revokeConfirm = { edge, userName: subjectName, resourceName, roleLabel };
    },

    // A type-grant edge isn't a single (role, resource) row to delete — the
    // click always means "revoke the whole type-grant" (every resource of
    // this type in this site, for this role), so look up the actual
    // RoleResourceTypeGrant row behind the edge and confirm that instead.
    async openTypeGrantRevokeConfirm(edge, resource, subjectName) {
      if (!resource) {
        this.error = t("atlas.revoke_type_grant_blocked");
        return;
      }
      try {
        const res = await fetch("/api/v1/acl/type-grants");
        if (!res.ok) throw new Error("HTTP " + res.status);
        const typeGrants = await res.json();
        const match = typeGrants.find(
            (g) => g.roleId === edge.roleId && g.siteId === resource.siteId && g.resourceType === resource.type
        );
        if (!match) {
          this.error = t("atlas.revoke_type_grant_blocked");
          return;
        }
        this.revokeConfirm = {
          edge,
          isTypeGrant: true,
          typeGrantId: match.id,
          userName: subjectName,
          roleLabel: edge.roleName,
          typeLabel: this.resourceTypeLabels[resource.type] || resource.type,
          siteName: match.siteName,
        };
      } catch (e) {
        this.error = t("atlas.error_revoke", { error: e.message });
      }
    },

    // A network-grant edge stands for a whole role → network grant, not one
    // resource: look up the row behind it and confirm removing that.
    async openNetworkGrantRevokeConfirm(edge, subjectName) {
      const siteId = edge.siteId || ((this.graph.resources || []).find((r) => r.id === edge.resourceId) || {}).siteId;
      const found = await this.findNetworkGrant(edge.roleId, siteId);
      if (!found) {
        this.error = t("atlas.revoke_network_grant_blocked");
        return;
      }
      this.revokeConfirm = {
        edge, isNetworkGrant: true, networkGrantId: found.id,
        userName: subjectName, roleLabel: edge.roleName || (found.roleName || ""), siteName: found.siteName,
      };
    },

    async findNetworkGrant(roleId, siteId) {
      try {
        const res = await fetch("/api/v1/acl/network-grants");
        if (!res.ok) throw new Error("HTTP " + res.status);
        return (await res.json()).find((g) => g.roleId === roleId && g.siteId === siteId) || null;
      } catch (e) {
        this.error = t("atlas.error_revoke", { error: e.message });
        return null;
      }
    },

    async deleteNetworkGrant(id) {
      const res = await fetch("/api/v1/acl/network-grants/" + id, { method: "DELETE" });
      if (!res.ok) {
        const errBody = await res.text();
        throw new Error("HTTP " + res.status + (errBody ? " — " + errBody.slice(0, 200) : ""));
      }
    },

    // From the drag dialog, when the grant it would create already exists.
    async removeNetworkGrantFromDialog() {
      const d = this.networkGrantDialog;
      if (!d || !d.roleId) return;
      this.networkGrantSaving = true;
      this.error = null;
      try {
        const found = await this.findNetworkGrant(d.roleId, d.siteId);
        if (found) await this.deleteNetworkGrant(found.id);
        this.networkGrantDialog = null;
        await this.load();
      } catch (e) {
        this.error = t("atlas.error_revoke", { error: e.message });
      } finally {
        this.networkGrantSaving = false;
      }
    },

    cancelRevokeConfirm() {
      this.revokeConfirm = null;
    },

    async confirmRevokeEdge() {
      if (!this.revokeConfirm) return;
      if (this.revokeConfirm.isTypeGrant) {
        await this.confirmRevokeTypeGrant();
        return;
      }
      if (this.revokeConfirm.isNetworkGrant) {
        this.revokeSaving = true;
        this.error = null;
        try {
          await this.deleteNetworkGrant(this.revokeConfirm.networkGrantId);
          this.revokeConfirm = null;
          await this.load();
        } catch (e) {
          this.error = t("atlas.error_revoke", { error: e.message });
        } finally {
          this.revokeSaving = false;
        }
        return;
      }
      const edge = this.revokeConfirm.edge;
      this.revokeSaving = true;
      this.error = null;
      try {
        const url = edge.kind === "role" ? "/api/v1/acl/matrix"
            : edge.kind === "site-direct" ? "/api/v1/acl/site-grants"
            : "/api/v1/acl/user-grants";
        const body = edge.kind === "role"
            ? { grants: [{ roleId: edge.roleId, resourceId: edge.resourceId, allPorts: false, portIds: [] }] }
            : edge.kind === "site-direct"
            ? { siteId: edge.subjectId, resourceId: edge.resourceId, allPorts: false, portIds: [] }
            : { userId: edge.subjectId, resourceId: edge.resourceId, allPorts: false, portIds: [] };
        const res = await fetch(url, {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify(body),
        });
        if (!res.ok) {
          const errBody = await res.text();
          throw new Error("HTTP " + res.status + (errBody ? " — " + errBody.slice(0, 200) : ""));
        }
        this.revokeConfirm = null;
        await this.load();
      } catch (e) {
        this.error = t("atlas.error_revoke", { error: e.message });
      } finally {
        this.revokeSaving = false;
      }
    },

    async confirmRevokeTypeGrant() {
      const typeGrantId = this.revokeConfirm.typeGrantId;
      this.revokeSaving = true;
      this.error = null;
      try {
        const res = await fetch("/api/v1/acl/type-grants/" + typeGrantId, { method: "DELETE" });
        if (!res.ok) {
          const errBody = await res.text();
          throw new Error("HTTP " + res.status + (errBody ? " — " + errBody.slice(0, 200) : ""));
        }
        this.revokeConfirm = null;
        await this.load();
      } catch (e) {
        this.error = t("atlas.error_revoke", { error: e.message });
      } finally {
        this.revokeSaving = false;
      }
    },

    // ── Network diagnostics (ADR-0025) — admin-triggered ping/path-latency probe ──

    async loadDiagAvailability() {
      try {
        const res = await fetch("/api/v1/diagnostics/availability");
        if (res.ok) this.diagAvailability = await res.json();
      } catch { /* action just stays enabled; the probe itself will report the real error */ }
    },

    // Who's actually connected right now, so the "mobile/roaming" circle can
    // show it and a connected user's own peer becomes a diagnostics target —
    // same idea as the site-gateway peer, just for a client device instead of
    // a site. A snapshot at load time, not live-refreshed — good enough to
    // decide "is this worth pinging", same one-shot posture as the rest of
    // this dialog (ADR-0025 §6, no persisted/live history in v1).
    async loadConnectedPeers() {
      try {
        const res = await fetch("/api/v1/peers/live");
        if (!res.ok) return;
        const live = await res.json();
        const byUser = {};
        const gatewayById = {};
        for (const p of live) {
          if (p.type === "site") {
            if (p.id) gatewayById[p.id] = p; // site peers: gateway hover card, not the user map below
            continue;
          }
          if (!p.userId) continue;
          (byUser[p.userId] || (byUser[p.userId] = [])).push(p);
        }
        for (const peers of Object.values(byUser)) {
          peers.sort((a, b) => new Date(b.lastHandshake) - new Date(a.lastHandshake));
        }
        this.connectedPeersByUserId = byUser;
        this.gatewayLiveByPeerId = gatewayById;
      } catch { /* the mobile circle just shows everyone as "unknown", no worse than before this existed */ }
    },

    pathHopLabel(hop) {
      if (hop.kind === "hub") return t("atlas.diagnostics_hop_hub");
      if (hop.kind === "site-gateway") return t("atlas.diagnostics_hop_gateway", { peer: hop.name, site: hop.detail });
      if (hop.kind === "peer") return hop.name; // the peer itself is the destination — no further detail to show
      return hop.name + (hop.detail ? " (" + hop.detail + ")" : "");
    },

    tracepathHopLabel(hop) {
      return hop.host
          ? t("atlas.diagnostics_hop_row", { ttl: hop.ttl, host: hop.host, ms: hop.ms != null ? hop.ms : "?" })
          : t("atlas.diagnostics_hop_no_reply", { ttl: hop.ttl });
    },

    // Deterministic hub -> [site-gateway] -> resource chain — mirrors
    // ResourceResource.resolveDiagnosticsPath() exactly, but computed here
    // from data already in `graph` instead of waiting on the server. The
    // route itself never depends on the probe's outcome (only reachability/
    // latency do), so there's nothing to actually wait for before drawing
    // it — this is what lets the overlay line appear the instant the dialog
    // opens instead of only after the first ping response lands.
    pathHopsForResource(resourceId) {
      const resource = this.graph.resources.find((r) => r.id === resourceId);
      if (!resource) return null;
      const path = [{ kind: "hub", id: null, name: t("atlas.diagnostics_hop_hub"), detail: null }];
      const site = (this.graph.sites || []).find((s) => s.id === resource.siteId);
      if (site && site.gatewayPeerId) {
        path.push({ kind: "site-gateway", id: site.gatewayPeerId, name: site.gatewayPeerName, detail: site.name });
      }
      path.push({ kind: "resource", id: resource.id, name: resource.name, detail: resource.ip });
      return path;
    },

    // Same idea for a direct peer probe (a site's gateway peer, or a
    // connected user's own client peer) — mirrors PeerResource's own
    // hub -> peer chain.
    pathHopsForPeer(peerId, peerName) {
      return [
        { kind: "hub", id: null, name: t("atlas.diagnostics_hop_hub"), detail: null },
        { kind: "peer", id: peerId, name: peerName || peerId, detail: null },
      ];
    },

    // targetKind selects the endpoint base — /api/v1/resources/{id} for a
    // Resource, /api/v1/peers/{id} for a site's gateway peer probed directly
    // (ADR-0025). Same modal, same ping/tracepath UI either way.
    openDiagnostics(resourceId) {
      const resource = this.graph.resources.find((r) => r.id === resourceId);
      if (!resource) return;
      this.diagModal = {
        targetKind: "resource", targetId: resourceId, targetName: resource.name,
        path: this.pathHopsForResource(resourceId), ping: null, pingLoading: true, pingError: null,
        tracepath: null, traceLoading: false, traceError: null,
        mtr: null, mtrLoading: false, mtrError: null,
      };
      this.runPing();
    },

    openDiagnosticsForPeer(peerId, peerName) {
      this.diagModal = {
        targetKind: "peer", targetId: peerId, targetName: peerName || peerId,
        path: this.pathHopsForPeer(peerId, peerName), ping: null, pingLoading: true, pingError: null,
        tracepath: null, traceLoading: false, traceError: null,
        mtr: null, mtrLoading: false, mtrError: null,
      };
      this.runPing();
    },

    closeDiagnostics() {
      this.diagModal = null;
    },

    diagBaseUrl(m) {
      return m.targetKind === "peer" ? "/api/v1/peers/" + m.targetId : "/api/v1/resources/" + m.targetId;
    },

    async runPing() {
      if (!this.diagModal) return;
      const m = this.diagModal;
      m.pingLoading = true;
      m.pingError = null;
      try {
        const res = await fetch(this.diagBaseUrl(m) + "/diagnostics/ping", { method: "POST" });
        if (!res.ok) {
          const body = await res.text();
          throw new Error(body || ("HTTP " + res.status));
        }
        const data = await res.json();
        m.ping = data;
        m.path = data.path;
      } catch (e) {
        m.pingError = t("atlas.diagnostics_error", { error: e.message });
      } finally {
        m.pingLoading = false;
      }
    },

    async runTracepath() {
      if (!this.diagModal) return;
      const m = this.diagModal;
      m.traceLoading = true;
      m.traceError = null;
      try {
        const res = await fetch(this.diagBaseUrl(m) + "/diagnostics/tracepath", { method: "POST" });
        if (!res.ok) {
          const body = await res.text();
          throw new Error(body || ("HTTP " + res.status));
        }
        const data = await res.json();
        m.tracepath = data;
        m.path = data.path;
      } catch (e) {
        m.traceError = t("atlas.diagnostics_error", { error: e.message });
      } finally {
        m.traceLoading = false;
      }
    },

    async runMtr() {
      if (!this.diagModal) return;
      const m = this.diagModal;
      m.mtrLoading = true;
      m.mtrError = null;
      try {
        const res = await fetch(this.diagBaseUrl(m) + "/diagnostics/mtr", { method: "POST" });
        if (!res.ok) {
          const body = await res.text();
          throw new Error(body || ("HTTP " + res.status));
        }
        const data = await res.json();
        m.mtr = data;
        m.path = data.path;
      } catch (e) {
        m.mtrError = t("atlas.diagnostics_error", { error: e.message });
      } finally {
        m.mtrLoading = false;
      }
    },
  },
  template: `
    <div class="page-header" style="display: flex; align-items: baseline; justify-content: space-between; flex-wrap: wrap; gap: var(--space-3)">
      <h1>{{ t('atlas.title') }}</h1>
      <div v-if="graph" style="display: flex; gap: var(--space-5)">
        <div v-for="s in [
          { label: t('atlas.stat_sites'), value: stats.sites },
          { label: t('atlas.stat_devices'), value: stats.devices },
          { label: t('atlas.stat_users'), value: stats.users },
          { label: t('atlas.stat_grants'), value: stats.grants, hint: t('atlas.stat_grants_hint') },
        ]" :key="s.label" style="text-align: center" :title="s.hint || ''">
          <div style="font-size: var(--text-xl); font-weight: 700; line-height: 1">{{ s.value }}</div>
          <div class="muted" style="font-size: var(--text-xs); text-transform: uppercase; letter-spacing: 0.05em">{{ s.label }}</div>
        </div>
      </div>
    </div>

    <div v-if="error" class="error-banner">{{ error }}</div>

    <p class="muted" style="font-size: var(--text-sm); margin: 0 0 var(--space-3)">
      {{ t('atlas.legend_hint') }} {{ t('atlas.legend_connected_hint') }}
    </p>

    <!-- Type/user filter chips — same inclusive-filter pattern as the topology
         map's type row (empty selection = show everything; picking one or
         more chips narrows to just those). Unlike the topology map, Atlas
         also gets a user row, plus one combined reset once either is active. -->
    <div v-if="graph && resourceTypes.length > 0" style="display: flex; flex-wrap: wrap; gap: var(--space-2); margin-bottom: var(--space-2); font-family: var(--font-sans)">
      <button @click="clearTypeFilter"
              :class="['btn', 'btn-sm', activeTypes.size === 0 ? 'btn-secondary' : 'btn-ghost']"
              style="font-size: var(--text-xs); text-transform: none; letter-spacing: 0; height: 24px; padding: 0 10px; display: inline-flex; align-items: center; gap: 5px">
        {{ t('topology.filter_all') }}
        <span style="font-family: var(--font-mono); opacity: 0.6">{{ graph.resources.length }}</span>
      </button>
      <button v-for="ty in resourceTypes" :key="ty.key" @click="toggleTypeFilter(ty.key)"
              :class="['btn', 'btn-sm', activeTypes.has(ty.key) ? 'btn-secondary' : 'btn-ghost']"
              style="font-size: var(--text-xs); text-transform: none; letter-spacing: 0; height: 24px; padding: 0 10px; display: inline-flex; align-items: center; gap: 5px">
        <Icon :name="ty.key" :size="13" />
        {{ ty.label }}
        <span style="font-family: var(--font-mono); opacity: 0.6">{{ ty.count }}</span>
      </button>
    </div>

    <div v-if="graph && graph.users.length > 0" style="display: flex; gap: var(--space-3); align-items: center; margin-bottom: var(--space-4); flex-wrap: wrap">
      <select class="select" v-model="userFilterRoleId" style="max-width: 220px">
        <option value="">{{ t('atlas.filter_all_users') }}</option>
        <option v-for="r in graph.roles" :key="r.id" :value="r.id">{{ r.name }}</option>
      </select>
      <div style="position: relative; max-width: 220px; flex: 1 1 auto; min-width: 140px">
        <input type="search" class="input" v-model="userSearchQuery"
               :placeholder="t('atlas.user_search_placeholder')"
               @input="onUserSearchInput" @keydown="onUserSearchKeydown"
               @focus="onUserSearchInput" @blur="onUserSearchBlur"
               style="width: 100%; height: 32px; font-size: var(--text-sm)" />
        <ul v-if="userSearchOpen && userSearchQuery.trim()" class="card"
            style="position: absolute; top: 100%; left: 0; right: 0; z-index: 10; margin-top: 2px; padding: var(--space-1) 0; list-style: none; max-height: 240px; overflow-y: auto">
          <li v-if="userSearchResults.length === 0" style="padding: var(--space-2) var(--space-3); font-size: var(--text-sm); color: var(--fg3)">
            {{ t('atlas.user_search_no_match') }}
          </li>
          <li v-for="(u, i) in userSearchResults" :key="u.id" @mousedown.prevent="selectUserFromSearch(u)"
              :style="{ padding: 'var(--space-2) var(--space-3)', cursor: 'pointer', fontSize: 'var(--text-sm)',
                        background: i === userSearchIndex ? 'var(--surface-hover)' : 'transparent' }">
            <div>{{ u.name }}</div>
            <div style="font-size: var(--text-xs); color: var(--fg3); font-family: var(--font-mono)">{{ u.email }}</div>
          </li>
        </ul>
      </div>
      <!-- Reach of the focused user. In this row and only hidden, never removed:
           in the row below it broke the line on every selection and moved the
           diagram under the pointer (see the focus badge there). -->
      <span class="muted" :style="{ fontSize: 'var(--text-xs)', display: 'flex', gap: 'var(--space-3)', alignItems: 'center', visibility: blastRadius ? 'visible' : 'hidden' }">
        <span :title="t('atlas.blast_resources_hint')">
          <strong style="font-family: var(--font-mono)">{{ blastRadius ? blastRadius.resources : 0 }}</strong> {{ t('atlas.blast_resources') }}
        </span>
        <span :title="t('atlas.blast_sites_hint')">
          <strong style="font-family: var(--font-mono)">{{ blastRadius ? blastRadius.sites : 0 }}</strong> {{ t('atlas.blast_sites') }}
        </span>
        <span>
          <strong style="font-family: var(--font-mono)">{{ blastRadius ? blastRadius.grants : 0 }}</strong> {{ t('atlas.blast_grants') }}
        </span>
        <span class="badge badge-warning" :style="{ fontSize: 'var(--text-xs)', visibility: blastRadius && blastRadius.hasNetworkGrant ? 'visible' : 'hidden' }">
          <Icon name="shield" :size="11" /> {{ t('atlas.blast_network_grant') }}
        </span>
      </span>
      <button v-if="filtersActive" class="btn btn-ghost btn-sm" @click="clearAllFilters">
        <Icon name="trash" :size="13" /> {{ t('atlas.filters_clear') }}
      </button>
    </div>

    <div style="display: flex; gap: var(--space-3); align-items: center; margin-bottom: var(--space-4); flex-wrap: wrap">
      <select class="select" v-model="selectedRoleId" style="max-width: 260px">
        <option value="">{{ t('atlas.pick_role') }}</option>
        <option v-for="r in (graph ? graph.roles : [])" :key="r.id" :value="r.id">{{ r.name }}</option>
      </select>
      <span class="muted" style="font-size: var(--text-sm)">{{ grantModeLabel }}</span>

      <!-- Always rendered (never v-if) and only visibility-toggled: this row
           can wrap onto two lines on narrow viewports, and an appearing/
           disappearing element here would shift the diagram below by a full
           line — including mid-interaction, right between two clicks on the
           same user node (select, then click again to deselect), landing
           the second click on whatever node the page reflow put under the
           still-stationary cursor instead of the one the admin meant. -->
      <span class="badge" :style="{ display: 'flex', alignItems: 'center', gap: '6px', visibility: (selectedUserId || selectedResourceId || selectedSiteId || selectedPeerId) ? 'visible' : 'hidden' }">
        {{ focusLabel || ' ' }}
        <button class="btn btn-ghost btn-sm" style="padding: 0 4px" @click="clearFocus" :aria-label="t('atlas.focus_clear')" :title="t('atlas.focus_clear')" :tabindex="(selectedUserId || selectedResourceId || selectedSiteId || selectedPeerId) ? 0 : -1">✕</button>
      </span>

      <!-- ADR-0025: a probe target is always a focused, known Resource, the
           site's own gateway peer, or a connected user's own client peer —
           never free text. Grayed out (not hidden) with an actionable title
           when ping itself is missing on the hub — same "degrade honestly"
           posture as the DNS resolver's own status page. A focused user with
           no *currently connected* peer gets no action at all — there is
           nothing reachable to probe. A user with exactly one connected
           device keeps the single generic button; two or more (e.g. laptop
           + phone both online) get one button each, named by device, so
           every one of them stays individually pingable instead of only
           ever reaching the most-recently-handshook device. -->
      <button v-if="selectedResourceId || selectedPeerId" class="btn btn-ghost btn-sm"
              :disabled="diagAvailability && !diagAvailability.ping"
              :title="diagAvailability && !diagAvailability.ping ? t('atlas.diagnostics_unavailable', { tool: 'ping' }) : ''"
              @click="selectedPeerId ? openDiagnosticsForPeer(selectedPeerId, focusedPeerName)
                    : openDiagnostics(selectedResourceId)">
        <Icon name="activity" :size="14" /> {{ t('atlas.diagnostics_action') }}
      </button>
      <button v-else-if="selectedUserConnectedPeers.length === 1" class="btn btn-ghost btn-sm"
              :disabled="diagAvailability && !diagAvailability.ping"
              :title="diagAvailability && !diagAvailability.ping ? t('atlas.diagnostics_unavailable', { tool: 'ping' }) : ''"
              @click="openDiagnosticsForPeer(selectedUserConnectedPeers[0].id, focusedUserName)">
        <Icon name="activity" :size="14" /> {{ t('atlas.diagnostics_action') }}
      </button>
      <template v-else-if="selectedUserConnectedPeers.length > 1">
        <button v-for="peer in selectedUserConnectedPeers" :key="peer.id" class="btn btn-ghost btn-sm"
                :disabled="diagAvailability && !diagAvailability.ping"
                :title="diagAvailability && !diagAvailability.ping ? t('atlas.diagnostics_unavailable', { tool: 'ping' }) : ''"
                @click="openDiagnosticsForPeer(peer.id, peer.name || peer.id)">
          <Icon name="activity" :size="14" /> {{ t('atlas.diagnostics_action_device', { device: peer.name || peer.id }) }}
        </button>
      </template>

      <div style="display: flex; gap: var(--space-2); margin-left: auto">
        <button class="btn btn-sm" :class="gapsOpen ? 'btn-secondary' : 'btn-ghost'" :aria-expanded="gapsOpen ? 'true' : 'false'"
                :disabled="!accessGaps" :title="t('atlas.gaps_hint')" @click="toggleGaps">
          <Icon name="eye" :size="14" /> {{ t('atlas.gaps_action') }}
          <span v-if="accessGaps" style="font-family: var(--font-mono); opacity: 0.6">{{ accessGaps.total }}</span>
        </button>
        <button class="btn btn-sm" :class="tool === 'grant' ? 'btn-primary' : 'btn-ghost'" @click="tool = 'grant'">
          <Icon name="link" :size="14" /> {{ t('atlas.tool_grant') }}
        </button>
        <!-- Danger, not primary: this mode's every click deletes a grant, and
             the toggle is the only thing on screen saying which mode is armed. -->
        <button class="btn btn-sm" :class="tool === 'revoke' ? 'btn-danger' : 'btn-ghost'" @click="tool = 'revoke'">
          <Icon name="unlink" :size="14" /> {{ t('atlas.tool_revoke') }}
        </button>
      </div>
    </div>

    <div v-if="loading" class="muted">{{ t('common.loading') }}</div>

    <div v-else-if="graph && graph.users.length === 0" class="empty-state">
      <p>{{ t('atlas.empty_no_users') }}</p>
    </div>

    <div v-else-if="graph && graph.resources.length === 0" class="empty-state">
      <p>{{ t('atlas.empty_no_resources') }}</p>
    </div>

    <template v-else-if="graph">
      <div class="card card-pad" style="position: relative">
        <AtlasDiagram :graph="graph" :tool="tool" :highlighted-user-ids="highlightedUserIds" :selected-user-id="selectedUserId" :selected-resource-id="selectedResourceId"
                       :selected-site-id="selectedSiteId"
                       :selected-role-id="selectedRoleId"
                       :selected-peer-id="selectedPeerId"
                       :row-hover-key="rowHoverKey"
                       :connected-user-ids="Object.keys(connectedPeersByUserId)"
                       :connected-peers-by-user-id="connectedPeersByUserId"
                       :connected-gateway-peer-ids="Object.keys(gatewayLiveByPeerId)"
                       :gateway-peer-live-by-id="gatewayLiveByPeerId"
                       :hub-ip4="graph.hubIp4" :hub-ip6="graph.hubIp6"
                       :active-types="Array.from(activeTypes)" :active-user-ids="Array.from(activeUserIds)"
                       :probe-path="diagModal ? diagModal.path : null" :probe-label="probeLabel" :probe-reachable="probeReachable"
                       :probe-pending="probePending"
                       @drag-grant="onDragGrant" @drag-grant-network="onDragGrantNetwork" @revoke-edge="onRevokeEdge" @edge-click="onEdgeClick" @user-click="onUserClick" @resource-click="onResourceClick" @peer-click="onPeerClick" @site-click="onSiteClick" />

        <!-- Edge detail panel (A1 — Warum-Kette): click on an edge in grant mode
             shows the grant chain: who → via what → which resource, plus ports
             and redundancy hints. Same docked-panel pattern as diagnostics. -->
        <div v-if="edgeDetail && !diagModal" class="card" style="position: absolute; top: var(--space-3); right: var(--space-3); width: 280px;
                    z-index: 5; padding: var(--space-3);
                    box-shadow: var(--shadow-lg, 0 8px 24px rgba(0,0,0,0.18))">
          <div style="display: flex; align-items: baseline; justify-content: space-between; gap: var(--space-2); margin-bottom: var(--space-3)">
            <strong style="font-size: var(--text-sm)">{{ t('atlas.edge_detail_title') }}</strong>
            <button class="btn btn-ghost btn-sm" style="padding: 0 4px; flex-shrink: 0" @click="closeEdgeDetail" :aria-label="t('atlas.diagnostics_close')">✕</button>
          </div>
          <div style="display: flex; flex-direction: column; gap: var(--space-2); font-size: var(--text-sm)">
            <div style="display: flex; align-items: center; gap: var(--space-2)">
              <Icon name="identity" :size="14" />
              <span style="font-weight: 600">{{ edgeDetail.userName }}</span>
            </div>
            <div style="padding-left: 20px; color: var(--fg3); font-size: var(--text-xs)">↓ {{ edgeDetail.chainLabel }}</div>
            <div style="display: flex; align-items: center; gap: var(--space-2)">
              <Icon :name="edgeDetail.edge.kind === 'network-grant' ? 'networks' : 'resources'" :size="14" />
              <span style="font-weight: 600">{{ edgeDetail.resourceName }}</span>
            </div>
            <div style="margin-top: var(--space-1); font-size: var(--text-xs); color: var(--fg3)">
              <span class="eyebrow">{{ t('atlas.edge_detail_ports') }}</span>
              <span class="mono" style="margin-left: var(--space-1)">{{ edgeDetail.portsLabel || '—' }}</span>
            </div>
            <div v-if="edgeDetail.redundant" style="font-size: var(--text-xs); margin-top: var(--space-1); padding: 6px 8px; border-radius: 6px; background: var(--warning-bg); color: var(--warning-fg); display: flex; align-items: flex-start; gap: 5px; line-height: 1.4">
              <Icon name="shield" :size="11" style="flex-shrink: 0; margin-top: 1px" /> {{ edgeDetail.othersLabel }}
            </div>
            <div v-else-if="edgeDetail.othersLabel" style="font-size: var(--text-xs); margin-top: var(--space-1); color: var(--fg2); line-height: 1.4">
              {{ edgeDetail.othersLabel }}
            </div>
          </div>
        </div>

        <!-- Review list (A2): same docked place as the two panels above and below,
             which take precedence while they are open. -->
        <div v-if="gapsOpen && accessGaps && !edgeDetail && !diagModal" class="card" role="region" :aria-label="t('atlas.gaps_title')"
             style="position: absolute; top: var(--space-3); right: var(--space-3); width: 300px; max-width: calc(100% - var(--space-3) * 2);
                    max-height: calc(70vh - var(--space-3) * 2); overflow-y: auto; z-index: 5; padding: var(--space-3);
                    box-shadow: var(--shadow-lg, 0 8px 24px rgba(0,0,0,0.18))">
          <div style="display: flex; align-items: baseline; justify-content: space-between; gap: var(--space-2); margin-bottom: var(--space-3)">
            <strong style="font-size: var(--text-sm)">{{ t('atlas.gaps_title') }}</strong>
            <button class="btn btn-ghost btn-sm" style="padding: 0 4px; flex-shrink: 0" @click="gapsOpen = false" :aria-label="t('atlas.diagnostics_close')">✕</button>
          </div>
          <div v-if="accessGaps.total === 0" style="display: flex; align-items: flex-start; gap: var(--space-2); font-size: var(--text-sm)">
            <Icon name="check" :size="14" style="flex-shrink: 0; margin-top: 2px" /> {{ t('atlas.gaps_none') }}
          </div>
          <section v-for="section in gapSections" :key="section.key" style="margin-bottom: var(--space-3)">
            <h3 style="margin: 0 0 2px; font-size: var(--text-sm); font-weight: 600; display: flex; justify-content: space-between; gap: var(--space-2)">
              {{ section.title }}
              <span class="mono" style="font-weight: 400; color: var(--fg3)">{{ section.items.length }}</span>
            </h3>
            <p style="margin: 0 0 var(--space-1); font-size: var(--text-xs); line-height: 1.4; color: var(--fg3)">{{ section.hint }}</p>
            <ul style="list-style: none; margin: 0; padding: 0">
              <li v-for="item in section.items" :key="item.key">
                <button class="btn btn-sm" :class="item.active ? 'btn-secondary' : 'btn-ghost'" :aria-pressed="item.active ? 'true' : 'false'"
                        style="width: 100%; height: auto; padding: 4px 6px; justify-content: flex-start; text-align: left; white-space: normal"
                        @click="focusFromGaps(item.focus)">
                  <Icon :name="item.icon" :size="14" style="flex-shrink: 0" />
                  <span style="min-width: 0; overflow-wrap: anywhere">
                    {{ item.name }}
                    <span style="display: block; font-size: var(--text-xs); font-weight: 400; color: var(--fg3)">{{ item.detail }}</span>
                  </span>
                </button>
              </li>
            </ul>
          </section>
        </div>

        <!-- Network diagnostics (ADR-0025): docked beside the graph, not a modal —
             the whole point is seeing the probed hub -> [site-gateway] -> target
             chain highlighted live on the diagram (AtlasDiagram's probe overlay)
             at the same time as the numbers, not one hidden behind the other.
             No backdrop: the graph underneath stays interactive. -->
        <div v-if="diagModal" class="card" style="position: absolute; top: var(--space-3); right: var(--space-3); width: 300px;
                    max-height: calc(70vh - var(--space-3) * 2); overflow-y: auto; z-index: 5; padding: var(--space-3);
                    box-shadow: var(--shadow-lg, 0 8px 24px rgba(0,0,0,0.18))">
          <div style="display: flex; align-items: baseline; justify-content: space-between; gap: var(--space-2); margin-bottom: var(--space-3)">
            <strong style="font-size: var(--text-sm)">{{ t('atlas.diagnostics_title', { resource: diagModal.targetName }) }}</strong>
            <button class="btn btn-ghost btn-sm" style="padding: 0 4px; flex-shrink: 0" @click="closeDiagnostics">✕</button>
          </div>

          <div v-if="diagModal.path" style="margin-bottom: var(--space-3)">
            <h3 style="margin: 0 0 4px; font-size: 10px; font-weight: 600; color: var(--fg2); text-transform: uppercase; letter-spacing: 0.05em">
              {{ t('atlas.diagnostics_path_title') }}
            </h3>
            <div class="mono" style="font-size: var(--text-xs)">
              <span v-for="(hop, i) in diagModal.path" :key="i">
                <span v-if="i > 0"> → </span>{{ pathHopLabel(hop) }}
              </span>
            </div>
          </div>

          <div style="margin-bottom: var(--space-3)">
            <h3 style="margin: 0 0 4px; font-size: 10px; font-weight: 600; color: var(--fg2); text-transform: uppercase; letter-spacing: 0.05em; display: flex; align-items: center; gap: 6px">
              {{ t('atlas.diagnostics_ping_title') }}
              <button class="btn btn-ghost btn-sm" style="padding: 2px; height: auto; text-transform: none; letter-spacing: 0"
                      :disabled="diagModal.pingLoading" :title="t('atlas.diagnostics_rerun')" @click="runPing">
                <Icon name="rotate" :size="12" />
              </button>
            </h3>
            <div v-if="diagModal.pingLoading" class="muted" style="font-size: var(--text-xs)">{{ t('common.loading') }}</div>
            <div v-else-if="diagModal.pingError" class="error-banner" style="font-size: var(--text-xs)">{{ diagModal.pingError }}</div>
            <div v-else-if="diagModal.ping">
              <p style="margin: 0 0 4px">
                <span :class="['badge', 'status-pill', diagModal.ping.reachable ? 'badge-success' : 'badge-danger']">
                  <Icon :name="diagModal.ping.reachable ? 'check' : 'unlink'" :size="12" />
                  {{ diagModal.ping.reachable ? t('atlas.diagnostics_reachable') : t('atlas.diagnostics_unreachable') }}
                </span>
              </p>
              <p class="mono" style="margin: 0; font-size: var(--text-xs)">
                {{ t('atlas.diagnostics_stats', { received: diagModal.ping.received, sent: diagModal.ping.sent, loss: diagModal.ping.lossPercent }) }}
              </p>
              <p v-if="diagModal.ping.reachable" class="mono muted" style="margin: 2px 0 0; font-size: var(--text-xs)">
                {{ t('atlas.diagnostics_rtt', { min: diagModal.ping.minMs, avg: diagModal.ping.avgMs, max: diagModal.ping.maxMs }) }}
              </p>
            </div>
          </div>

          <div style="margin-bottom: var(--space-3)">
            <h3 style="margin: 0 0 4px; font-size: 10px; font-weight: 600; color: var(--fg2); text-transform: uppercase; letter-spacing: 0.05em; display: flex; align-items: center; gap: 6px">
              {{ t('atlas.diagnostics_tracepath_title') }}
              <button v-if="diagModal.tracepath" class="btn btn-ghost btn-sm" style="padding: 2px; height: auto; text-transform: none; letter-spacing: 0"
                      :disabled="diagModal.traceLoading" :title="t('atlas.diagnostics_rerun')" @click="runTracepath">
                <Icon name="rotate" :size="12" />
              </button>
            </h3>
            <div v-if="diagModal.traceLoading" class="muted" style="font-size: var(--text-xs)">{{ t('common.loading') }}</div>
            <template v-else>
              <div v-if="diagModal.traceError" class="error-banner" style="font-size: var(--text-xs); margin-bottom: var(--space-2)">{{ diagModal.traceError }}</div>
              <ul v-if="diagModal.tracepath" class="mono" style="margin: 0; padding-left: var(--space-4); font-size: var(--text-xs)">
                <li v-for="hop in diagModal.tracepath.hops" :key="hop.ttl">{{ tracepathHopLabel(hop) }}</li>
              </ul>
              <!-- Not v-else: same "don't dead-end on the error" fix as mtr below. -->
              <button v-if="!diagModal.tracepath" class="btn btn-ghost btn-sm"
                      :disabled="diagAvailability && !diagAvailability.tracepath"
                      :title="diagAvailability && !diagAvailability.tracepath ? t('atlas.diagnostics_unavailable', { tool: 'tracepath' }) : ''"
                      @click="runTracepath">
                {{ diagModal.traceError ? t('atlas.diagnostics_retry') : t('atlas.diagnostics_run_tracepath') }}
              </button>
            </template>
          </div>

          <!-- mtr (ADR-0025 §1): opportunistic upgrade over tracepath — per-hop
               loss % and aggregated RTT over several cycles, not just one shot.
               Only offered when actually detected on the hub; tracepath above
               always stays available as the baseline either way. -->
          <div v-if="diagAvailability && diagAvailability.mtr">
            <h3 style="margin: 0 0 4px; font-size: 10px; font-weight: 600; color: var(--fg2); text-transform: uppercase; letter-spacing: 0.05em; display: flex; align-items: center; gap: 6px">
              {{ t('atlas.diagnostics_mtr_title') }}
              <button v-if="diagModal.mtr" class="btn btn-ghost btn-sm" style="padding: 2px; height: auto; text-transform: none; letter-spacing: 0"
                      :disabled="diagModal.mtrLoading" :title="t('atlas.diagnostics_rerun')" @click="runMtr">
                <Icon name="rotate" :size="12" />
              </button>
            </h3>
            <div v-if="diagModal.mtrLoading" class="muted" style="font-size: var(--text-xs)">{{ t('common.loading') }}</div>
            <template v-else>
              <div v-if="diagModal.mtrError" class="error-banner" style="font-size: var(--text-xs); margin-bottom: var(--space-2)">{{ diagModal.mtrError }}</div>
              <table v-if="diagModal.mtr" class="table" style="font-size: var(--text-xs)">
                <thead>
                  <tr>
                    <th>{{ t('atlas.diagnostics_mtr_th_hop') }}</th>
                    <th>{{ t('atlas.diagnostics_mtr_th_loss') }}</th>
                    <th>{{ t('atlas.diagnostics_mtr_th_avg') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="hop in diagModal.mtr.hops" :key="hop.ttl">
                    <td class="mono">{{ hop.ttl }}. {{ hop.host || t('atlas.diagnostics_hop_no_reply_short') }}</td>
                    <td class="mono">{{ hop.lossPercent }}%</td>
                    <td class="mono">{{ hop.avgMs != null ? hop.avgMs + ' ms' : '—' }}</td>
                  </tr>
                </tbody>
              </table>
              <!-- Not v-else: a failed attempt (e.g. the shared per-target cooldown
                   rejecting a too-quick retry) must still offer another try, not
                   dead-end on the error banner forever. -->
              <button v-if="!diagModal.mtr" class="btn btn-ghost btn-sm" @click="runMtr">
                {{ diagModal.mtrError ? t('atlas.diagnostics_retry') : t('atlas.diagnostics_run_mtr') }}
              </button>
            </template>
          </div>
        </div>
      </div>

      <!-- Grant-kind color legend, directly under the graph so it isn't
           missed — the line color alone would fail color-blind readers, so
           each swatch carries its own text label (the label, not the color,
           is what actually distinguishes a kind). -->
      <div style="display: flex; flex-wrap: wrap; gap: var(--space-3); margin-top: var(--space-2); font-size: var(--text-xs)">
        <span v-for="item in edgeKindLegend" :key="item.kind" style="display: inline-flex; align-items: center; gap: 6px">
          <svg width="20" height="8" style="flex-shrink: 0">
            <line x1="0" y1="4" x2="20" y2="4" :stroke="item.color"
                  :stroke-width="item.kind === 'network-grant' ? 2.5 : 1.5"
                  :stroke-dasharray="item.kind === 'network-grant' ? '5 3' : null" />
          </svg>
          <span class="muted">{{ item.label }}</span>
        </span>
      </div>

      <div class="card card-pad" style="margin-top: var(--space-4)">
        <h2 style="margin: 0 0 var(--space-3); font-size: var(--text-md); font-weight: 600; color: var(--fg1)">
          {{ t('atlas.grants_table_title') }}
        </h2>
        <input v-if="grantsForTable.length > 0" type="search" class="input" v-model="grantsSearch"
               :placeholder="t('atlas.grants_search_ph')" :aria-label="t('atlas.grants_search_ph')"
               style="max-width: 320px; margin-bottom: var(--space-3)" />
        <table v-if="grantsForTable.length > 0" class="table">
          <thead>
            <tr>
              <th @click="grantsSortBy('kindLabel')" style="cursor: pointer; user-select: none; white-space: nowrap">
                {{ t('atlas.th_kind') }} <span class="muted" style="font-size: 10px">{{ grantsSortIcon('kindLabel') }}</span>
              </th>
              <th @click="grantsSortBy('userName')" style="cursor: pointer; user-select: none; white-space: nowrap">
                {{ t('atlas.th_subject') }} <span class="muted" style="font-size: 10px">{{ grantsSortIcon('userName') }}</span>
              </th>
              <th @click="grantsSortBy('roleName')" style="cursor: pointer; user-select: none; white-space: nowrap">
                {{ t('atlas.th_role') }} <span class="muted" style="font-size: 10px">{{ grantsSortIcon('roleName') }}</span>
              </th>
              <th @click="grantsSortBy('resourceName')" style="cursor: pointer; user-select: none; white-space: nowrap">
                {{ t('atlas.th_resource') }} <span class="muted" style="font-size: 10px">{{ grantsSortIcon('resourceName') }}</span>
              </th>
              <th @click="grantsSortBy('portsLabel')" style="cursor: pointer; user-select: none; white-space: nowrap">
                {{ t('atlas.th_ports') }} <span class="muted" style="font-size: 10px">{{ grantsSortIcon('portsLabel') }}</span>
              </th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in pagedGrantsForTable" :key="row.key"
                @mouseenter="rowHoverKey = row.key" @mouseleave="rowHoverKey = null">
              <td style="white-space: nowrap">
                <span style="display: inline-flex; align-items: center; gap: 6px">
                  <svg width="14" height="8" style="flex-shrink: 0">
                    <line x1="0" y1="4" x2="14" y2="4" :stroke="kindColor(row.kind)"
                          :stroke-width="row.kind === 'network-grant' ? 2.5 : 1.5"
                          :stroke-dasharray="row.kind === 'network-grant' ? '5 3' : null" />
                  </svg>
                  {{ row.kindLabel }}
                </span>
              </td>
              <td :style="'border-left: 3px solid ' + kindColor(row.kind)">{{ row.userName }}</td>
              <td>{{ row.roleName }}</td>
              <td>{{ row.resourceName }}</td>
              <td class="mono">{{ row.portsLabel }}</td>
            </tr>
          </tbody>
        </table>
        <p v-if="grantsForTable.length > 0 && sortedGrantsForTable.length === 0" class="muted" style="font-size: var(--text-sm)">{{ t('atlas.grants_search_none') }}</p>
        <div v-if="grantsForTable.length > 0" style="display: flex; align-items: center; gap: var(--space-3); margin-top: var(--space-3)">
          <button class="btn btn-ghost btn-sm" :disabled="grantsPageClamped <= 1" @click="grantsPrevPage">{{ t('atlas.grants_page_prev') }}</button>
          <button class="btn btn-ghost btn-sm" :disabled="grantsPageClamped >= grantsPageCount" @click="grantsNextPage">{{ t('atlas.grants_page_next') }}</button>
          <span class="muted" style="font-size: var(--text-sm)">{{ grantsPageInfo }}</span>
        </div>
        <p v-else class="muted" style="font-size: var(--text-sm)">{{ t('acl.type_grants_empty') }}</p>
      </div>
    </template>

    <div v-if="grantDialog" class="modal-backdrop" @click.self="cancelGrantDialog">
      <div class="modal" role="dialog" aria-modal="true">
        <div class="modal-header">
          <h2>{{ t('atlas.grant_dialog_title') }}</h2>
          <button class="btn btn-ghost btn-sm" @click="cancelGrantDialog">✕</button>
        </div>
        <div class="modal-body">
          <p style="margin: 0 0 var(--space-3)">
            <strong>{{ t('atlas.grant_dialog_mode') }}</strong> {{ grantModeLabel }} → {{ grantDialog.subjectName }} → {{ grantDialog.resourceName }}
          </p>

          <label style="display: flex; align-items: center; gap: var(--space-3); cursor: pointer; margin-bottom: var(--space-2)">
            <input type="radio" :value="true" v-model="grantDialog.allPorts" style="width: 16px; height: 16px; accent-color: var(--accent)" />
            {{ t('atlas.grant_dialog_all_ports') }}
          </label>
          <label v-if="grantDialog.ports.length > 0" style="display: flex; align-items: center; gap: var(--space-3); cursor: pointer">
            <input type="radio" :value="false" v-model="grantDialog.allPorts" style="width: 16px; height: 16px; accent-color: var(--accent)" />
            {{ t('atlas.grant_dialog_ports') }}
          </label>
          <div v-if="!grantDialog.allPorts" style="margin-left: var(--space-6); margin-top: var(--space-2); display: flex; flex-direction: column; gap: var(--space-2)">
            <label v-for="p in grantDialog.ports" :key="p.id" style="display: flex; align-items: center; gap: var(--space-3); cursor: pointer">
              <input type="checkbox" :value="p.id" v-model="grantDialog.portIds" style="width: 16px; height: 16px; accent-color: var(--accent)" />
              <span class="mono">{{ p.port }}/{{ p.transport }}</span>
              <span>{{ p.protocol }}</span>
            </label>
          </div>
        </div>
        <div class="modal-footer">
          <button type="button" class="btn btn-ghost" @click="cancelGrantDialog">{{ t('atlas.grant_dialog_cancel') }}</button>
          <button type="button" class="btn btn-primary" :disabled="grantSaving" @click="confirmGrantDialog">
            {{ grantSaving ? t('common.loading') : t('atlas.grant_dialog_confirm') }}
          </button>
        </div>
      </div>
    </div>

    <div v-if="networkGrantDialog" class="modal-backdrop" @click.self="cancelNetworkGrantDialog">
      <div class="modal" role="dialog" aria-modal="true">
        <div class="modal-header">
          <h2>{{ t('atlas.network_grant_dialog_title') }}</h2>
          <button class="btn btn-ghost btn-sm" @click="cancelNetworkGrantDialog">✕</button>
        </div>
        <div class="modal-body">
          <p style="margin: 0 0 var(--space-3)">{{ t('atlas.network_grant_dialog_lead', { user: networkGrantDialog.userName, site: networkGrantDialog.siteName }) }}</p>
          <label class="label" for="atlasNetworkGrantRole">{{ t('atlas.network_grant_dialog_role') }}</label>
          <select id="atlasNetworkGrantRole" class="select" v-model="networkGrantDialog.roleId">
            <option value="">{{ t('acl.network_grant_pick_role') }}</option>
            <option v-for="r in graph.roles" :key="r.id" :value="r.id">{{ r.name }}</option>
          </select>
          <p v-if="networkGrantExists" class="muted" style="margin: var(--space-3) 0 0">
            {{ t('atlas.network_grant_exists', { role: networkGrantRole.name, site: networkGrantDialog.siteName }) }}
          </p>
          <p v-else-if="networkGrantRole" style="margin: var(--space-3) 0 0">
            {{ t('atlas.network_grant_confirm', { role: networkGrantRole.name, site: networkGrantDialog.siteName }) }}
            {{ t('atlas.network_grant_dialog_members', { count: (networkGrantRole.memberUserIds || []).length }) }}
          </p>
        </div>
        <div class="modal-footer">
          <button type="button" class="btn btn-ghost" @click="cancelNetworkGrantDialog">{{ t('atlas.grant_dialog_cancel') }}</button>
          <button v-if="networkGrantExists" type="button" class="btn btn-danger" :disabled="networkGrantSaving" @click="removeNetworkGrantFromDialog">
            {{ networkGrantSaving ? t('common.loading') : t('atlas.network_grant_remove') }}
          </button>
          <button type="button" class="btn btn-primary" :disabled="networkGrantSaving || !networkGrantRole || networkGrantExists" @click="confirmNetworkGrantDialog">
            {{ networkGrantSaving ? t('common.loading') : t('atlas.network_grant_confirm_label') }}
          </button>
        </div>
      </div>
    </div>

    <div v-if="revokeConfirm" class="modal-backdrop" @click.self="cancelRevokeConfirm">
      <div class="modal" role="dialog" aria-modal="true">
        <div class="modal-header">
          <h2>{{ t('atlas.revoke_dialog_title') }}</h2>
          <button class="btn btn-ghost btn-sm" @click="cancelRevokeConfirm">✕</button>
        </div>
        <div class="modal-body">
          <p v-if="revokeConfirm.isTypeGrant" style="margin: 0">
            {{ t('atlas.revoke_type_grant_confirm', { user: revokeConfirm.userName, role: revokeConfirm.roleLabel, type: revokeConfirm.typeLabel, site: revokeConfirm.siteName }) }}
          </p>
          <p v-else-if="revokeConfirm.isNetworkGrant" style="margin: 0">
            {{ t('atlas.revoke_network_grant_confirm', { role: revokeConfirm.roleLabel, site: revokeConfirm.siteName }) }}
          </p>
          <p v-else style="margin: 0">
            {{ t('atlas.revoke_confirm', { user: revokeConfirm.userName, role: revokeConfirm.roleLabel, resource: revokeConfirm.resourceName }) }}
          </p>
        </div>
        <div class="modal-footer">
          <button type="button" class="btn btn-ghost" @click="cancelRevokeConfirm">{{ t('atlas.grant_dialog_cancel') }}</button>
          <button type="button" class="btn btn-danger" :disabled="revokeSaving" @click="confirmRevokeEdge">
            {{ revokeSaving ? t('common.loading') : t('atlas.tool_revoke') }}
          </button>
        </div>
      </div>
    </div>

  `,
});
