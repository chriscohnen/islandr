import { defineComponent } from "vue";
import { peerModalMixin, peerModalTemplate } from "/js/peerModal.js";
import { Icon } from "/js/Icons.js";
import { t, locale, relativeTime, formatDate, formatDay } from "/js/i18n.js";
import { connectionBadgeClass, connectionLabelKey } from "/js/peerStatus.js";
import { onEscape } from "/js/keyboard.js";
import { hub, loadHub } from "/js/hub.js";
import { confirmDialog } from "/js/confirmDialog.js";

// Flat list of every peer across every user. This is the main working surface
// for sysadmins ("show me everything connected"). User-scoped peer creation
// also lives here via a user picker inside the modal.
export default defineComponent({
  name: "PeersView",
  components: { Icon },
  props: {
    retention: { type: String, default: "never" },
  },
  mixins: [peerModalMixin],
  data() {
    return {
      peers: [],
      // peers-list-at-a-glance: peerId -> array of daily sample counts, oldest
      // first. Best-effort — an empty map just means no sparklines.
      activityByPeer: {},
      users: [],
      usersById: {},
      // peerId -> true for every peer with a recurring schedule (#47) — one
      // bulk fetch instead of a per-row request.
      scheduledPeerIds: {},
      loading: true,
      error: null,
      // Pre-selected user for the create modal (sticky, so creating many peers
      // for the same user does not require re-picking each time).
      createUserId: "",
      filterUserId: "",   // "" = all users
      search: "",         // free text: name, IP, owner, routed networks, public key
      filterRoadwarrior: false, // peer-roadwarrior-badge: show only currently-traveling devices
      sortKey: "updatedAt",
      sortDir: -1,        // -1 = desc, 1 = asc
      lang: locale.current,
      // wg import
      importModal: false,
      // Optional audit-log context when disabling a peer (#47) — asked via a
      // small modal instead of window.prompt(). Null = no modal open.
      disableReasonPeer: null,
      disableReasonInput: "",
      importCandidates: [],
      importLoading: false,
      importError: null,
      // Export of the managed peers as wg0.conf blocks. Islandr never writes
      // that file (its sudo covers nft and wg, not /etc/wireguard), so removal
      // would otherwise take every peer it configured with it.
      exporting: false,
      importSubmitting: false,
      importResults: null,
    };
  },
  computed: {
    // The interface these peers live on. Named in the import copy, so a hub
    // deployed with ISLANDR_WG_INTERFACE=wg1 does not read "Import from wg0".
    wgInterface() { return hub.wgInterface; },
    importSelectable() {
      return this.importCandidates.filter(c => c.importable);
    },
    importSelectedCount() {
      return this.importSelectable.filter(c => c.selected).length;
    },
    _lang() { return locale.current; },
    modalUserName() {
      const u = this.usersById[this.modalUserId];
      return u ? `${u.name} (${u.email})` : null;
    },
    visiblePeers() {
      // type !== 'site' guard matches the Benutzer column's own display rule
      // below (a site peer always shows "—" there, regardless of its raw
      // userId) — without it, a site peer whose userId happens to be
      // non-null (stale data, or a client that skipped server-side
      // validation) wrongly surfaces under a user it isn't actually owned
      // by, even though the table itself correctly shows no owner for it.
      let list = this.filterUserId
        ? this.peers.filter((p) => p.type !== "site" && p.userId === this.filterUserId)
        : [...this.peers];
      if (this.filterRoadwarrior) list = list.filter((p) => p.isRoadwarrior);
      const q = this.search.trim().toLowerCase();
      if (q) {
        list = list.filter((p) => [
          p.name, p.assignedIp, p.assignedIpv6, p.siteAllowedCidrs, p.publicKey,
          p.type === "site" ? "" : this.userNameFor(p.userId),
        ].some((v) => v && String(v).toLowerCase().includes(q)));
      }
      const k = this.sortKey;
      const d = this.sortDir;
      list.sort((a, b) => {
        let av = a[k], bv = b[k];
        if (k === "name") return d * av.localeCompare(bv);
        if (k === "assignedIp") {
          const diff = this.ipKey(a.assignedIp) - this.ipKey(b.assignedIp);
          // Ties are the routed networks below the IP: a gateway with more of
          // them is the bigger site, which is the useful order here.
          if (diff !== 0) return d * diff;
          const ac = (a.siteAllowedCidrs || "").split(",").filter((x) => x.trim()).length;
          const bc = (b.siteAllowedCidrs || "").split(",").filter((x) => x.trim()).length;
          return d * (bc - ac);
        }
        // Sites first ascending — a hub with a handful of gateways among many
        // clients is the case worth grouping, not the other way round.
        if (k === "type") {
          av = a.type === "site" ? 0 : 1;
          bv = b.type === "site" ? 0 : 1;
          if (av !== bv) return d * (av - bv);
          return a.name.localeCompare(b.name);
        }
        if (k === "enabled") return d * ((av ? 1 : 0) - (bv ? 1 : 0));
        if (k === "user") {
          // Same "—" for a site peer as the Benutzer column, regardless of
          // any stray userId on the row (see visiblePeers above).
          av = a.type === "site" ? "—" : this.userNameFor(a.userId);
          bv = b.type === "site" ? "—" : this.userNameFor(b.userId);
          return d * av.localeCompare(bv);
        }
        // dates / nulls
        if (!av && !bv) return 0;
        if (!av) return 1;
        if (!bv) return -1;
        return d * (av < bv ? -1 : av > bv ? 1 : 0);
      });
      return list;
    },
  },
  async mounted() {
    if (this.$route.query.user) this.filterUserId = this.$route.query.user;
    if (this.$route.query.q) this.search = this.$route.query.q;
    loadHub();
    // Needed for the hub badge on each row, so it must be there before the
    // first render — not only once a peer modal opens.
    this.loadEdgeHubs();
    await this.load();
    this._offEscape = onEscape(() => {
      if (this.importModal) this.closeImport();
      else if (this.disableReasonPeer) this.disableReasonPeer = null;
    });
  },
  beforeUnmount() {
    if (this._offEscape) this._offEscape();
  },
  methods: {
    t(key, vars) { return t(key, vars); },

    async load() {
      this.loading = true;
      this.error = null;
      try {
        const [peersRes, usersRes, schedulesRes, activityRes, edgeHubsRes] = await Promise.all([
          fetch("/api/v1/peers"),
          fetch("/api/v1/users"),
          fetch("/api/v1/peers/schedules"),
          // One call for the whole table, not one per row — the same endpoint
          // the dashboard heatmap uses, asked for a shorter span.
          fetch("/api/v1/peers/activity-heatmap?days=14"),
          // The list's hub badge needs names, and the mixin only fetched them
          // when a dialog opened — so until an admin opened one, every edge
          // peer wore its raw id. Best-effort: no hubs, no badges.
          fetch("/api/v1/edge-hubs"),
        ]);
        if (!peersRes.ok) throw new Error("Peers HTTP " + peersRes.status);
        if (!usersRes.ok) throw new Error("Users HTTP " + usersRes.status);
        this.peers = await peersRes.json();
        this.users = await usersRes.json();
        this.usersById = Object.fromEntries(this.users.map((u) => [u.id, u]));
        // Best-effort — a failed schedules fetch just means no indicator dots,
        // not a load failure for the whole page.
        this.scheduledPeerIds = {};
        if (schedulesRes.ok) {
          const schedules = await schedulesRes.json();
          this.scheduledPeerIds = Object.fromEntries(schedules.map((s) => [s.peerId, true]));
        }
        // Best-effort, same posture as the schedules above.
        this.activityByPeer = {};
        if (activityRes.ok) {
          const heatmap = await activityRes.json();
          for (const row of heatmap.peers || []) {
            this.activityByPeer[row.peerId] = row.sampleHits || [];
          }
        }
        if (edgeHubsRes.ok) {
          const hubs = await edgeHubsRes.json();
          this.edgeHubs = Array.isArray(hubs) ? hubs : [];
        }
        if (!this.createUserId && this.users.length > 0) {
          this.createUserId = this.users[0].id;
        }
      } catch (e) {
        this.error = t("peers.error_load", { error: e.message });
      } finally {
        this.loading = false;
      }
    },

    openCreate() {
      // No users yet: still allow a site peer (which needs no user). The modal
      // disables the client option with a hint to create a user first (F-3b).
      this.openCreatePeer(this.createUserId || null);
      if (!this.createUserId) this.peerType = "site";
    },

    async deletePeer(peerId) {
      if (!await confirmDialog(t("peers.confirm_delete"))) return;
      this.error = null;
      try {
        const res = await fetch("/api/v1/peers/" + peerId, { method: "DELETE" });
        if (!res.ok) throw new Error("HTTP " + res.status);
        await this.load();
      } catch (e) {
        this.error = t("peers.error_delete", { error: e.message });
      }
    },

    toggleEnabled(peer) {
      // Reason is optional context for the audit log only (#47), asked only
      // when disabling — re-enabling needs no reason and proceeds directly.
      if (!peer.enabled) {
        this.applyEnabledToggle(peer, true, null);
        return;
      }
      this.disableReasonPeer = peer;
      this.disableReasonInput = "";
    },

    confirmDisable() {
      const peer = this.disableReasonPeer;
      this.disableReasonPeer = null;
      this.applyEnabledToggle(peer, false, this.disableReasonInput.trim() || null);
    },

    async applyEnabledToggle(peer, enabling, reason) {
      this.error = null;
      try {
        const res = await fetch("/api/v1/peers/" + peer.id + "/enabled", {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ enabled: enabling, reason }),
        });
        if (!res.ok) throw new Error("HTTP " + res.status);
        await this.load();
      } catch (e) {
        this.error = t("peers.error_toggle", { error: e.message });
      }
    },

    onPeerCreated() {
      // From the mixin — reload to pick up the new row.
      this.load();
    },

    /**
     * Download the managed peers as [Peer] blocks for the server config. The
     * admin appends them; Islandr does not touch the file, which is what makes
     * it removable without stranding the tunnel.
     */
    async exportWgConf() {
      this.exporting = true;
      this.error = null;
      try {
        const res = await fetch("/api/v1/peers/wg-conf-export");
        if (!res.ok) throw new Error("HTTP " + res.status);
        const text = await res.text();
        const blob = new Blob([text], { type: "text/plain" });
        const blobUrl = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = blobUrl;
        a.download = this.wgInterface + "-islandr-peers.conf";
        a.click();
        URL.revokeObjectURL(blobUrl);
      } catch (e) {
        this.error = t("peers.export_error", { error: e.message });
      } finally {
        this.exporting = false;
      }
    },

    async openImport() {
      this.importModal = true;
      this.importError = null;
      this.importResults = null;
      this.importLoading = true;
      try {
        const res = await fetch("/api/v1/peers/wg-import-preview");
        if (!res.ok) throw new Error("HTTP " + res.status);
        const candidates = await res.json();
        // Pre-populate name from allowedIps and default user to first user
        // A candidate that already routes networks beyond its own address is a
        // gateway as far as wg is concerned — default it to site so importing 24
        // peers does not silently flatten the branch offices into clients.
        this.importCandidates = candidates.map(c => ({
          ...c,
          // Only what can actually be imported starts selected; the rest is
          // listed with the reason (see blockedReason in the DTO).
          selected: c.importable,
          name: (c.ipv4Importable && c.assignedIp) || c.assignedIpv6 || c.publicKey.slice(0, 8),
          type: c.siteAllowedCidrs ? "site" : "client",
          siteAllowedCidrs: c.siteAllowedCidrs || "",
          userId: c.siteAllowedCidrs ? "" : (this.users[0]?.id || ""),
        }));
      } catch (e) {
        this.importError = t("peers.import_error_load", { error: e.message });
      } finally {
        this.importLoading = false;
      }
    },

    setAllImportSelected(selected) {
      this.importCandidates.forEach(c => { if (c.importable) c.selected = selected; });
    },

    closeImport() {
      this.importModal = false;
      this.importCandidates = [];
      this.importResults = null;
      this.importError = null;
    },

    async submitImport() {
      const toImport = this.importCandidates.filter(c => c.selected && c.importable);
      if (toImport.length === 0) return;
      const siteWithoutCidrs = toImport.find(c => c.type === "site" && !c.siteAllowedCidrs.trim());
      if (siteWithoutCidrs) {
        this.importError = t("peers.import_error_site_cidrs", { name: siteWithoutCidrs.name });
        return;
      }
      this.importSubmitting = true;
      this.importError = null;
      try {
        const res = await fetch("/api/v1/peers/wg-import", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ peers: toImport.map(c => ({
            publicKey: c.publicKey,
            name: c.name,
            assignedIp: c.ipv4Importable ? c.assignedIp : null,
            assignedIpv6: c.ipv6Importable ? c.assignedIpv6 : null,
            userId: c.type === "site" ? null : (c.userId || null),
            type: c.type,
            siteAllowedCidrs: c.type === "site" ? c.siteAllowedCidrs.trim() : null,
          })) }),
        });
        if (!res.ok) {
          const body = await res.text();
          throw new Error("HTTP " + res.status + (body ? " — " + body.slice(0, 200) : ""));
        }
        this.importResults = await res.json();
        await this.load();
      } catch (e) {
        this.importError = t("peers.import_error_save", { error: e.message });
      } finally {
        this.importSubmitting = false;
      }
    },

    onPeerUpdated() {
      // Same shape — refresh the list so the edited row reflects the new state.
      this.load();
    },

    userNameFor(userId) {
      return this.usersById[userId]?.name || "?";
    },

    // Sortable as a number, not as text: "10.77.140.9" sorts after
    // "10.77.140.21" as a string, which is the opposite of what an operator
    // scanning a subnet expects. Peers with no IPv4 (v6-only) sort last.
    ipKey(ip) {
      if (!ip) return Number.MAX_SAFE_INTEGER;
      const parts = ip.split(".");
      if (parts.length !== 4) return Number.MAX_SAFE_INTEGER;
      return parts.reduce((acc, p) => acc * 256 + (parseInt(p, 10) || 0), 0);
    },

    sortBy(key) {
      if (this.sortKey === key) this.sortDir *= -1;
      else { this.sortKey = key; this.sortDir = 1; }
    },
    sortIcon(key) {
      if (this.sortKey !== key) return "↕";
      return this.sortDir === 1 ? "↑" : "↓";
    },
    // peers-actions-in-dialog: the hooks the shared peer dialog looks for.
    // Named rather than inlined so the dialog stays unaware of this view.
    onPeerToggleEnabled(peer) { this.toggleEnabled(peer); },
    onPeerDelete(peer) { this.deletePeer(peer.id); },
    deviceTypeLabel(p) {
      return { laptop: t('peers.dev_laptop'), desktop: t('peers.dev_desktop'),
               mobile: t('peers.dev_mobile'), tablet: t('peers.dev_tablet'),
               server: t('peers.dev_server'), other: t('peers.dev_other') }[p.deviceType]
             || t('peers.dev_other');
    },
    relativeTime(iso) { return relativeTime(iso); },
    formatDate(iso) { return formatDate(iso); },
    formatDay(iso) { return formatDay(iso); },
    /** peers-list-at-a-glance: the 14-day activity of one peer as bar heights
     *  in percent. Scaled against that peer's own busiest day, not a global
     *  maximum — the question this answers is "is this peer alive and how
     *  steadily", not "which peer is busiest", and a global scale would flatten
     *  every quiet peer into one indistinguishable line. */
    sparkline(peerId) {
      const hits = this.activityByPeer[peerId];
      if (!hits || hits.length === 0) return [];
      const max = Math.max(...hits);
      if (max <= 0) return hits.map(() => 0);
      return hits.map((h) => Math.round((h / max) * 100));
    },
    /** "2h 45m" / "3d 4h" — the current connected stretch, or null when the
     *  poller has no baseline for it (after a restart, see Peer.connectedSince).
     *  The caller falls back to the last handshake then. */
    connectedFor(p) {
      if (!p.connectedSince) return null;
      const ms = Date.now() - new Date(p.connectedSince).getTime();
      if (ms < 0) return null;
      const mins = Math.floor(ms / 60000);
      if (mins < 1) return t('peers.connected_just_now');
      const days = Math.floor(mins / 1440);
      const hours = Math.floor((mins % 1440) / 60);
      if (days > 0) return days + "d " + hours + "h";
      const rem = mins % 60;
      if (hours > 0) return hours + "h " + rem + "m";
      return rem + "m";
    },
    connectionBadgeClass(p) { return connectionBadgeClass(p); },
    connectionLabelKey(p) { return connectionLabelKey(p); },
  },
  template: `
    <div class="page-header">
      <h1>{{ t('peers.title') }}
        <span v-if="peers.length" class="muted" style="font-family: var(--font-mono); font-size: var(--text-md); margin-left: var(--space-3)">
          {{ visiblePeers.length }}<template v-if="filterUserId || search.trim() || filterRoadwarrior"> / {{ peers.length }}</template>
        </span>
      </h1>
      <div style="display: flex; gap: var(--space-3); align-items: center">
        <input class="input" type="search" style="height: 32px; width: 240px" v-model="search"
               :placeholder="t('peers.search_ph')" :aria-label="t('peers.search_ph')" autocomplete="off" />
        <label class="muted" for="filterUser" style="font-family: var(--font-sans); text-transform: none; letter-spacing: 0; font-size: var(--text-sm)">{{ t('peers.for_user') }}</label>
        <select id="filterUser" class="select" style="height: 32px; width: auto; min-width: 180px"
                v-model="filterUserId"
                @change="createUserId = filterUserId || (users[0] && users[0].id) || ''"
                :disabled="users.length === 0">
          <option value="">{{ t('peers.all_users') }}</option>
          <option v-for="u in users" :key="u.id" :value="u.id">{{ u.name }}</option>
        </select>
        <label style="display: flex; align-items: center; gap: var(--space-1); font-family: var(--font-sans); font-size: var(--text-sm)">
          <input type="checkbox" v-model="filterRoadwarrior" style="width: 15px; height: 15px; accent-color: var(--accent); margin: 0" />
          {{ t('peers.filter_roadwarrior') }}
        </label>
        <button class="btn btn-primary btn-sm" @click="openCreate" :disabled="users.length === 0">{{ t('peers.create_btn') }}</button>
        <button class="btn btn-ghost btn-sm" @click="openImport">{{ t('peers.import_btn', { iface: wgInterface }) }}</button>
        <button class="btn btn-ghost btn-sm" @click="exportWgConf" :disabled="exporting" :title="t('peers.export_hint', { iface: wgInterface })">{{ t('peers.export_btn', { iface: wgInterface }) }}</button>
      </div>
    </div>

    <div v-if="error" class="error-banner">{{ error }}</div>

    <div v-if="loading" style="display: flex; flex-direction: column; gap: var(--space-3)">
      <div v-for="i in 5" :key="i" style="display: flex; gap: var(--space-4); align-items: center">
        <div class="skeleton" style="width: 24px; height: 24px; border-radius: var(--radius-full)"></div>
        <div class="skeleton" style="flex: 2; height: 14px"></div>
        <div class="skeleton" style="flex: 1; height: 14px"></div>
        <div class="skeleton" style="width: 60px; height: 14px"></div>
        <div class="skeleton" style="flex: 1; height: 14px"></div>
      </div>
    </div>

    <div v-else-if="peers.length === 0" class="empty-state">
      <h2>{{ t('peers.empty_title') }}</h2>
      <p>{{ t('peers.empty_desc') }}</p>
    </div>

    <!-- peers-table-density: the action cell no longer wraps, which keeps
         rows one line tall and pushes the table past narrow viewports
         instead. This is the way out: columns stay readable and the buttons
         stay reachable. -->
    <div v-else class="table-xscroll">
    <table class="table">
      <thead>
        <tr>
          <th @click="sortBy('name')" style="cursor: pointer; user-select: none; white-space: nowrap; width: 22%">
            {{ t('peers.th_name') }} <span class="muted" style="font-size: 10px">{{ sortIcon('name') }}</span>
          </th>
          <th @click="sortBy('type')" style="cursor: pointer; user-select: none; white-space: nowrap">
            {{ t('peers.th_type') }} <span class="muted" style="font-size: 10px">{{ sortIcon('type') }}</span>
          </th>
          <th @click="sortBy('user')" style="cursor: pointer; user-select: none; white-space: nowrap">
            {{ t('peers.th_user') }} <span class="muted" style="font-size: 10px">{{ sortIcon('user') }}</span>
          </th>
          <th @click="sortBy('assignedIp')" style="cursor: pointer; user-select: none; white-space: nowrap">
            {{ t('peers.th_ip') }} <span class="muted" style="font-size: 10px">{{ sortIcon('assignedIp') }}</span>
          </th>
          <th @click="sortBy('updatedAt')" style="cursor: pointer; user-select: none; white-space: nowrap">
            {{ t('peers.th_updated') }} <span class="muted" style="font-size: 10px">{{ sortIcon('updatedAt') }}</span>
          </th>
          <th @click="sortBy('enabled')" style="cursor: pointer; user-select: none; white-space: nowrap">
            {{ t('peers.th_status') }} <span class="muted" style="font-size: 10px">{{ sortIcon('enabled') }}</span>
          </th>
          <!-- Sortable, like every other column that answers a question about
               the peer itself. The comparator below already handles ISO dates
               and puts "never connected" last in both directions; only the
               handle was missing, which made this the one column you could
               read but not order by. -->
          <th @click="sortBy('lastSeenAt')" style="cursor: pointer; user-select: none; white-space: nowrap">
            {{ t('peers.th_handshake') }} <span class="muted" style="font-size: 10px">{{ sortIcon('lastSeenAt') }}</span>
          </th>
          <th>{{ t('peers.th_activity') }}</th>
          <th class="table-actions"></th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="p in visiblePeers" :key="p.id">
          <!-- peers-row-flags: roadwarrior top-left, edge hub bottom-left. They
               were pills inside the type cell, which widened a column that is
               mostly one short word and made the row read as a list of tags
               rather than a device. -->
          <td class="peer-name-cell">
            <span v-if="p.isRoadwarrior" class="rw-flag" tabindex="0" role="note" :aria-label="t('peers.roadwarrior_badge')">
              <span class="rw-band" aria-hidden="true">{{ t('peers.roadwarrior_badge') }}</span>
            </span>
            <span v-if="p.edgeHubId" class="edge-flag" tabindex="0" role="note"
                  :aria-label="t('peers.hub_badge', { name: edgeHubName(p.edgeHubId) })">
              <span class="edge-band" aria-hidden="true">{{ t('peers.hub_badge', { name: edgeHubName(p.edgeHubId) }) }}</span>
            </span>
            {{ p.name }}
            <!-- No pre-shared key: the only protection against someone who
                 learns the hub's private key. Active devices only; a disabled
                 one is off the interface. Under the name, not in the status
                 cell, which is already two lines tall. Icon + text. -->
            <div v-if="p.enabled && !p.hasPresharedKey" style="margin-top: 3px">
              <span class="badge badge-warning" :title="t('peers.psk_missing_hint')">
                <Icon name="key" :size="11" />{{ t('peers.psk_missing') }}
              </span>
            </div>
          </td>
          <td>
            <!-- The icon carries it and the word is the tooltip: this column
                 held one short, highly repetitive word per row and cost more
                 width than it earned. The label stays reachable by pointer and
                 by screen reader, so nothing is hidden, only quieter. -->
            <span v-if="p.type === 'site'" class="badge badge-info">{{ t('peers.type_site') }}</span>
            <span v-else style="display: inline-flex; align-items: center; color: var(--fg2)"
                  :title="deviceTypeLabel(p)" :aria-label="deviceTypeLabel(p)" role="img">
              <Icon :name="p.deviceType && p.deviceType !== 'other' ? p.deviceType : 'peers'" :size="17" />
            </span>
          </td>
          <td>
            <span v-if="p.type === 'site'" class="muted">—</span>
            <span v-else>{{ userNameFor(p.userId) }}</span>
          </td>
          <td>
            <div class="mono">{{ p.assignedIp || p.assignedIpv6 }}</div>
            <div v-if="p.type === 'site' && p.siteAllowedCidrs" class="mono" style="font-size: var(--text-xs); color: var(--fg3); margin-top: 2px">
              → {{ p.siteAllowedCidrs }}
            </div>
          </td>
          <td class="muted" :title="formatDate(p.updatedAt)">{{ relativeTime(p.updatedAt) }}</td>
          <td>
            <span v-if="!p.enabled" class="badge badge-neutral">
              <span class="dot"></span>{{ t('peers.status_disabled') }}
            </span>
            <span v-else :class="['badge', connectionBadgeClass(p)]">
              <span class="dot"></span>{{ t(connectionLabelKey(p)) }}
            </span>
            <!-- The duration qualifies the status, so it sits under the badge
                 rather than under the handshake timestamp. As a third line in
                 that cell it wrapped the date with it, which is what made
                 every row in this table three lines tall. -->
            <div v-if="connectedFor(p)" class="muted" style="font-size: var(--text-xs); margin-top: 3px">
              {{ t('peers.connected_since_short', { d: connectedFor(p) }) }}
            </div>
            <div style="margin-top: 4px; display: flex; flex-direction: column; gap: 2px">
              <span v-if="p.validUntil" class="muted" style="font-size: var(--text-xs)">
                {{ t('peers.expires_label', { date: formatDay(p.validUntil) }) }}
              </span>
              <span v-if="scheduledPeerIds[p.id]" class="muted" style="font-size: var(--text-xs)">
                {{ t('peers.has_schedule') }}
              </span>
              <!-- The owner asked, from "My access", for this device to go
                   away — disabled already, but the row survives until an
                   admin does the actual delete. Status is never color-only:
                   icon + text, the badge is reinforcement. -->
              <span v-if="p.deletionRequestedAt" class="badge badge-warning" style="width: fit-content">
                <Icon name="trash" :size="11" />{{ t('peers.deletion_requested') }}
              </span>
            </div>
          </td>
          <td class="muted" :title="p.lastSeenAt ? formatDate(p.lastSeenAt) : ''">{{ p.lastSeenAt ? relativeTime(p.lastSeenAt) : "—" }}</td>
          <td>
            <!-- peers-list-at-a-glance: 14 days of activity, scaled per peer.
                 A bar of zero height still draws its baseline, so a quiet day
                 reads as "measured, nothing there" rather than as a gap. -->
            <span v-if="sparkline(p.id).length" class="peer-spark" :title="t('peers.activity_hint')">
              <i v-for="(h, i) in sparkline(p.id)" :key="i" :class="{ 'is-quiet': h === 0 }" :style="{ height: Math.max(h, 12) + '%' }"></i>
            </span>
            <span v-else class="muted">—</span>
          </td>
          <td class="table-actions">
            <button class="btn btn-ghost btn-sm" @click="openEditPeer(p)"><Icon name="edit" :size="13" />{{ t('peers.btn_edit') }}</button>
            <button class="btn btn-ghost btn-sm" @click="openReshow(p.userId, p.id)"><Icon name="qr-code" :size="13" />{{ t('peers.btn_qr') }}</button>
          </td>
        </tr>
      </tbody>
    </table>
    </div>

    ${peerModalTemplate}

    <!-- Optional reason when disabling a peer (#47) -->
    <div v-if="disableReasonPeer" class="modal-backdrop" @click.self="disableReasonPeer = null">
      <div class="modal" role="dialog" aria-modal="true">
        <div class="modal-header">
          <h2>{{ t('peers.disable_reason_title') }}</h2>
          <button class="btn btn-ghost btn-sm" @click="disableReasonPeer = null">✕</button>
        </div>
        <div class="modal-body">
          <p class="muted" style="margin-top: 0">{{ t('peers.disable_reason_hint', { name: disableReasonPeer.name }) }}</p>
          <div class="field" style="margin-bottom: 0">
            <label for="disableReason">{{ t('peers.disable_reason_label') }}</label>
            <input id="disableReason" class="input" v-model="disableReasonInput"
                   :placeholder="t('peers.disable_reason_placeholder')"
                   @keyup.enter="confirmDisable" autofocus />
          </div>
        </div>
        <div class="modal-footer">
          <button type="button" class="btn btn-ghost" @click="disableReasonPeer = null">{{ t('peer.btn_cancel') }}</button>
          <button type="button" class="btn btn-primary" @click="confirmDisable">{{ t('peers.btn_disable') }}</button>
        </div>
      </div>
    </div>

    <!-- wg import modal -->
    <div v-if="importModal" class="modal-backdrop" @click.self="closeImport">
      <div class="modal" role="dialog" aria-modal="true" style="max-width: 880px">
        <div class="modal-header">
          <h2>{{ t('peers.import_title', { iface: wgInterface }) }}</h2>
          <button class="btn btn-ghost btn-sm" @click="closeImport">✕</button>
        </div>
        <div class="modal-body">
          <div v-if="importError" class="error-banner" style="margin-bottom: var(--space-3)">{{ importError }}</div>

          <div v-if="importLoading" class="muted">{{ t('common.loading') }}</div>

          <div v-else-if="importResults">
            <p style="margin-bottom: var(--space-3)">
              {{ importResults.filter(r => r.status === 'imported').length }} {{ t('peers.import_done') }}
            </p>
            <table class="table" style="font-size: var(--text-sm)">
              <thead><tr><th>Key</th><th>Status</th></tr></thead>
              <tbody>
                <tr v-for="r in importResults" :key="r.publicKey">
                  <td class="mono" style="font-size: 11px">{{ r.publicKey.slice(0,16) }}…</td>
                  <td>{{ r.status }}</td>
                </tr>
              </tbody>
            </table>
            <div style="margin-top: var(--space-4)">
              <button class="btn btn-primary btn-sm" @click="closeImport">{{ t('common.close') }}</button>
            </div>
          </div>

          <div v-else-if="importCandidates.length === 0" class="muted">
            {{ t('peers.import_empty', { iface: wgInterface }) }}
          </div>

          <div v-else>
            <p class="muted" style="margin-bottom: var(--space-3); font-size: var(--text-sm)">{{ t('peers.import_hint', { iface: wgInterface }) }}</p>
            <div style="margin-bottom: var(--space-2); display:flex; align-items:center; gap:var(--space-2); flex-wrap:wrap">
              <button type="button" class="btn btn-ghost btn-sm"
                      :disabled="importSelectedCount === importSelectable.length"
                      @click="setAllImportSelected(true)">{{ t('peers.import_select_all') }}</button>
              <button type="button" class="btn btn-ghost btn-sm"
                      :disabled="importSelectedCount === 0"
                      @click="setAllImportSelected(false)">{{ t('peers.import_select_none') }}</button>
              <span class="muted" style="font-size: var(--text-sm)">
                {{ t('peers.import_selected_count', { selected: importSelectedCount, total: importSelectable.length }) }}
              </span>
            </div>
            <table class="table" style="font-size: var(--text-sm)">
              <thead>
                <!-- Explicit widths: .input/.select are width:100%, so without
                     them the browser squeezes a column down to its control's
                     chevron and the value looks missing rather than clipped. -->
                <tr>
                  <th style="width: 32px"></th>
                  <th style="width: 150px">{{ t('peers.import_th_key') }}</th>
                  <th style="width: 120px">{{ t('peers.import_th_ip') }}</th>
                  <th>{{ t('peers.import_th_name') }}</th>
                  <th style="width: 110px">{{ t('peers.import_th_type') }}</th>
                  <th style="width: 190px">{{ t('peers.import_th_user') }}</th>
                </tr>
              </thead>
              <tbody>
                <template v-for="c in importCandidates" :key="c.publicKey">
                <tr :style="c.alreadyExists ? 'opacity:0.45' : ''">
                  <td>
                    <input type="checkbox" v-model="c.selected" :disabled="!c.importable"
                           style="width:15px;height:15px;accent-color:var(--accent);margin:0" />
                  </td>
                  <td class="mono" style="font-size:11px">{{ c.publicKey.slice(0,16) }}…
                    <span v-if="c.alreadyExists" class="badge badge-neutral" style="margin-left:4px;font-size:10px">{{ t('peers.import_exists') }}</span>
                    <span v-else-if="c.blockedReason" class="badge badge-neutral" style="margin-left:4px;font-size:10px">{{ t('peers.import_blocked') }}</span>
                  </td>
                  <td class="mono">
                    <!-- The width sits on the inner element: a cell that may break anywhere
                         shrinks to one character on a narrow screen. -->
                    <div style="min-width:120px;overflow-wrap:anywhere">
                      <div v-if="c.assignedIp || !c.assignedIpv6">{{ c.assignedIp || '—' }}</div>
                      <div v-if="c.assignedIpv6" :style="c.assignedIp ? 'font-size:var(--text-xs);color:var(--fg3)' : ''">{{ c.assignedIpv6 }}</div>
                    </div>
                  </td>
                  <!-- The reason the row cannot be selected, over the columns that have nothing to set. -->
                  <td v-if="c.blockedReason" colspan="3">
                    <div class="field-hint" style="margin:0">{{ t('peers.import_blocked_' + c.blockedReason.replaceAll('-', '_')) }}</div>
                  </td>
                  <template v-else>
                  <td>
                    <template v-if="c.importable">
                      <input class="input" style="height:28px;font-size:var(--text-sm);padding:2px 6px"
                             v-model="c.name" :disabled="!c.selected" placeholder="Name" />
                      <div v-if="c.assignedIpv6 && !c.ipv6Importable" class="field-hint" style="margin-top:2px">{{ t('peers.import_without_ipv6') }}</div>
                      <div v-if="c.assignedIp && !c.ipv4Importable" class="field-hint" style="margin-top:2px">{{ t('peers.import_without_ipv4') }}</div>
                    </template>
                    <span v-else class="muted">—</span>
                  </td>
                  <td>
                    <select v-if="c.importable" class="select" style="height:28px;font-size:var(--text-sm)"
                            v-model="c.type" :disabled="!c.selected">
                      <option value="client">Client</option>
                      <option value="site">Site</option>
                    </select>
                    <span v-else class="muted">—</span>
                  </td>
                  <td>
                    <select v-if="c.importable && c.type === 'client'" class="select" style="height:28px;font-size:var(--text-sm)"
                            v-model="c.userId" :disabled="!c.selected">
                      <option value="">{{ t('peers.import_no_user') }}</option>
                      <option v-for="u in users" :key="u.id" :value="u.id">{{ u.name }}</option>
                    </select>
                    <span v-else-if="c.importable" class="muted">{{ t('peers.import_site_no_user') }}</span>
                    <span v-else class="muted">—</span>
                  </td>
                  </template>
                </tr>
                <tr v-if="c.importable && c.type === 'site'">
                  <td></td>
                  <td colspan="5" style="padding-top:0">
                    <label class="eyebrow" style="display:block; margin-bottom:2px">{{ t('peers.import_th_cidrs') }}</label>
                    <input class="input mono" style="height:28px;font-size:var(--text-sm);padding:2px 6px"
                           v-model="c.siteAllowedCidrs" :disabled="!c.selected"
                           placeholder="192.168.50.0/24, 10.20.0.0/16" />
                    <div class="field-hint" style="margin-top:2px">{{ t('peers.import_cidrs_hint') }}</div>
                  </td>
                </tr>
                </template>
              </tbody>
            </table>
            <div style="margin-top: var(--space-4); display:flex; gap:var(--space-3)">
              <button class="btn btn-primary btn-sm" :disabled="importSubmitting || !importCandidates.some(c => c.selected && c.importable)" @click="submitImport">
                {{ importSubmitting ? t('common.saving') : t('peers.import_btn_confirm') }}
              </button>
              <button class="btn btn-ghost btn-sm" @click="closeImport">{{ t('common.cancel') }}</button>
            </div>
          </div>
        </div>
      </div>
    </div>
  `,
});
