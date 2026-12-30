// Shared mixin for the Peer-Create / Edit / Reshow modal.
// Used by UsersView (create per user) and PeersView (create + edit, picks a
// user via dropdown).
//
// The host view must expose:
//   - props: { retention: String }       — drives banner copy
//   - data:  modalUserName (computed)    — display label inside the modal
//   - method onPeerCreated()             — called after a successful create so
//                                          the host can refresh its list
//   - method onPeerUpdated() (optional)  — called after a successful update
//
// The peer-create modal has three key-import modes (generate / public-only /
// both). The edit modal does NOT show the key import block, but the type IS
// editable there: a peer imported from an existing wg interface arrives as a
// client unless told otherwise, and correcting that by delete-and-recreate
// would throw away its activity history. The public key is
// shown read-only for reference; to actually rotate it, use the "Rotate key"
// control (issue #46) — server-generates a fresh keypair, replaces it on the
// hub immediately, and shows the new .conf/QR once, same shape as create.
import { t, formatDate } from "/js/i18n.js";
import { onEscape } from "/js/keyboard.js";
import { hub, loadHub } from "/js/hub.js";

export const peerModalMixin = {
  created() {
    // UsersView opens this modal too and never loads settings itself.
    loadHub();
  },
  data() {
    return {
      modalMode: null, // null | "create" | "edit" | "secret"
      modalUserId: null,
      // Peer being edited (only set in "edit" mode) — used to compare against
      // the form values so we can decide whether to nudge the secret modal
      // afterwards (IP / CIDR change means the client needs a new .conf).
      editPeerId: null,
      editOriginalIps: "",
      editOriginalCidrs: null,
      editPeerPublicKey: null,
      editMtu: null,
      editKeepalive: null,
      editIncludeDns: true,
      editPeerKeyRotatedAt: null,
      editPeerPskRotatedAt: null,
      keyRotateArmed: false,
      keyRotating: false,

      // One-time expiry (#47/#10) — date-only <input type="date"> value
      // ("YYYY-MM-DD") or "" for none. Expires at that date's end (23:59:59
      // local) — see submitEditPeer.
      editValidUntil: "",
      // Recurring weekly enable window (#47). weekdayMask bit0=Mon...bit6=Sun.
      editScheduleEnabled: false,
      editScheduleWeekdayMask: 0,
      editScheduleFrom: "08:00",
      editScheduleTo: "18:00",
      editScheduleLoading: false,
      editScheduleError: null,

      newPeer: { name: "", assignedIp: "", assignedIpv6: "" },
      hubWithoutIpv4: false,
      // Peer kind: "client" (single device) or "site" (gateway exposing a
      // downstream network — see PRD §7).
      peerType: "client",
      deviceType: "laptop",
      // peer-hub-assignment (ADR-I-0003): which hub this peer will dial in at.
      // "" = the central hub, which has no row in edge_hubs and is therefore
      // the empty option rather than an id.
      edgeHubId: "",
      // Loaded here rather than taken from the host view: every other list the
      // modal needs (users) the host already had: this one it did not, and a
      // new prop would make every embedder pass it through.
      edgeHubs: [],
      isRoadwarrior: false,
      siteAllowedCidrs: "",
      // Deployment's WireGuard interface — the key-import copy names it, and a
      // hardcoded "wg0" would tell an operator on wg1 to run the wrong command.
      hub,
      // Type the edit modal opened with, so a switch can be called out before saving.
      editOriginalType: "client",
      editOriginalUserId: null,
      // Name des Hubs, an dem dieser Peer hängt — nur zur Anzeige. Die
      // Zuordnung ist nach dem Anlegen unveränderlich (ADR-I-0003), deshalb
      // ein Text und kein Feld.
      editHubLabel: "",
      // peer-hub-move-to-edge: the edge an already-central peer should be sent
      // to on save. "" = leave it at the central hub.
      editMoveToHub: "",
      // The networks behind this gateway: they move with it, so the dialog names
      // them before anyone saves. null = could not be loaded.
      editGatewayNetworks: [],
      editPeerRef: null,
      // Geocoding — meaningful for type='site' only (physical gateway device location).
      siteLat: "",
      siteLng: "",
      siteLocationLabel: "",
      // Key-import mode for the create form.
      importMode: "generate", // "generate" | "public-only" | "both"
      importPublicKey: "",
      importPrivateKey: "",
      // PSK (create form)
      generatePresharedKey: true,
      // PSK (edit form): null = no change, "rotate" = regenerate, "remove" = clear
      pskAction: null,
      editHasPsk: false,
      pskSyncing: false,
      pskSyncResult: null,  // null | "found" | "not_found" | "error"
      creatingPeer: false,
      peerError: null,
      secret: null, // { peer, privateKey, conf, qrPngBase64, presharedKey }
      secretIsReshow: false,
      // Per-peer .conf options, editable directly from the reveal/reshow dialog
      // (mirrors the edit modal's mtu/keepalive/includeDns fields) so an admin
      // can tweak and regenerate the .conf/QR without leaving this view.
      secretEditMtu: null,
      secretEditKeepalive: null,
      secretEditIncludeDns: true,
      secretApplying: false,
      secretApplyError: null,
      copyState: "idle",
    };
  },
  computed: {
    /** Where a device may be put. An edge that is switched off is not offered any more, but the
     *  devices already there stay, so `edgeHubs` keeps it: their hub still needs its name. */
    offeredEdgeHubs() {
      return this.edgeHubs.filter((e) => e.enabled !== false);
    },
  },
  // Mixin lifecycle hooks merge with the host view's own (Vue calls both),
  // so this covers PeersView and UsersView from one place.
  mounted() {
    this._offPeerModalEscape = onEscape(() => {
      if (this.pskAction) { this.pskAction = null; return; }
      if (this.modalMode) this.closeModal();
    });
  },
  beforeUnmount() {
    if (this._offPeerModalEscape) this._offPeerModalEscape();
  },
  watch: {
    // Reseed the reveal-dialog option fields whenever a new secret is shown —
    // covers create, reshow, and the edit-flow's auto-reopened secret alike,
    // from one place instead of every call site that sets `secret`.
    secret(v) {
      if (!v || !v.peer) return;
      this.secretEditMtu = v.peer.mtu || null;
      this.secretEditKeepalive = v.peer.persistentKeepalive ?? null;
      this.secretEditIncludeDns = v.peer.includeDns !== false;
      this.secretApplyError = null;
    },
  },
  methods: {
    /** Best-effort: with no edge hubs configured — the normal case — the
     *  selector does not appear and every peer is a central-hub peer, exactly
     *  as before this field existed. Needed by the edit modal too, which has
     *  to turn a stored id back into a name. */
    async loadEdgeHubs() {
      try {
        const res = await fetch("/api/v1/edge-hubs");
        const list = res.ok ? await res.json() : [];
        this.edgeHubs = Array.isArray(list) ? list : [];
      } catch {
        this.edgeHubs = [];
      }
    },

    async loadGatewayNetworks(peerId) {
      this.editGatewayNetworks = [];
      try {
        const res = await fetch("/api/v1/sites");
        if (!res.ok) throw new Error("HTTP " + res.status);
        const names = (await res.json()).filter((s) => s.gatewayPeerId === peerId).map((s) => s.name);
        if (this.editPeerId === peerId) this.editGatewayNetworks = names;
      } catch {
        if (this.editPeerId === peerId) this.editGatewayNetworks = null;
      }
    },

    /** Falls back to the raw id rather than a dash: an id is ugly but it is
     *  the truth, and an edge that was deleted cannot leave a peer behind
     *  anyway (EdgeHubService refuses while peers still point at it). */
    edgeHubName(id) {
      if (!id) return "";
      const hit = this.edgeHubs.find((e) => e.id === id);
      return hit ? hit.name : id;
    },

    async openCreatePeer(userId) {
      this.modalMode = "create";
      this.modalUserId = userId;
      this.newPeer = { name: "", assignedIp: "", assignedIpv6: "" };
      this.peerType = "client";
      this.deviceType = "laptop";
      this.edgeHubId = "";
      this.isRoadwarrior = false;
      this.siteAllowedCidrs = "";
      this.siteLat = "";
      this.siteLng = "";
      this.siteLocationLabel = "";
      this.importMode = "generate";
      this.importPublicKey = "";
      this.importPrivateKey = "";
      this.generatePresharedKey = true;
      this.peerError = null;
      this.secret = null;
      this.secretIsReshow = false;
      // Which hubs this peer could dial in at. Best-effort like the address
      // pre-fill below: with no edge hubs configured — the normal case — the
      // selector simply does not appear and every peer is a central-hub peer,
      // exactly as before this field existed.
      await this.loadEdgeHubs();
      // Pre-fill assignedIp with the next free address in the configured
      // subnet. Best-effort: on error (e.g. subnet exhausted, settings broken)
      // leave the field empty so the admin can still type one in.
      try {
        const res = await fetch("/api/v1/peers/next-ip");
        if (res.ok) {
          const body = await res.json();
          // Guard: the user could have closed the modal again before the
          // request returned. Only fill if we're still on the same create.
          if (this.modalMode === "create" && this.modalUserId === userId) {
            this.newPeer.assignedIp = body.assignedIp || "";
          }
        }
        // 412 = no IPv4 subnet in the settings: no address to type in either.
        this.hubWithoutIpv4 = res.status === 412;
      } catch {
        // ignore — admin types it manually
      }
      // Pre-fill assignedIpv6 with next free IPv6 address (best-effort, only if wgSubnet6 is set)
      try {
        const res6 = await fetch("/api/v1/peers/next-ip6");
        if (res6.ok) {
          const body6 = await res6.json();
          if (this.modalMode === "create" && this.modalUserId === userId) {
            this.newPeer.assignedIpv6 = body6.assignedIpv6 || "";
          }
        }
        // 412 = wgSubnet6 not configured → leave field empty, no error
      } catch {
        // ignore
      }
    },

    // A peer needs one address at least, and that may be the IPv6 one (BR-048).
    hasPeerAddress() {
      return !!(this.newPeer.assignedIp.trim() || this.newPeer.assignedIpv6.trim());
    },

    async submitCreatePeer() {
      if (!this.newPeer.name || !this.hasPeerAddress()) return;
      if (this.peerType !== 'site' && !this.modalUserId) return;

      const payload = {
        name: this.newPeer.name,
        assignedIp: this.newPeer.assignedIp.trim(),
        assignedIpv6: this.newPeer.assignedIpv6.trim() || null,
        type: this.peerType,
        deviceType: this.peerType === "client" ? this.deviceType : null,
        edgeHubId: this.edgeHubId || null,
        generatePresharedKey: this.generatePresharedKey,
      };
      if (this.peerType === "site") {
        if (!this.siteAllowedCidrs.trim()) {
          this.peerError = t("peer.err_site_cidr");
          return;
        }
        payload.siteAllowedCidrs = this.siteAllowedCidrs.trim();
        payload.lat = this.siteLat !== "" ? parseFloat(this.siteLat) : null;
        payload.lng = this.siteLng !== "" ? parseFloat(this.siteLng) : null;
        payload.locationLabel = this.siteLocationLabel.trim() || null;
      }
      if (this.importMode === "public-only") {
        if (!this.importPublicKey.trim()) {
          this.peerError = t("peer.err_pubkey_missing");
          return;
        }
        payload.publicKey = this.importPublicKey.trim();
      } else if (this.importMode === "both") {
        if (!this.importPublicKey.trim() || !this.importPrivateKey.trim()) {
          this.peerError = t("peer.err_both_keys");
          return;
        }
        payload.publicKey = this.importPublicKey.trim();
        payload.privateKey = this.importPrivateKey.trim();
      }

      this.creatingPeer = true;
      this.peerError = null;
      try {
        const url = this.peerType === "site"
            ? "/api/v1/peers"
            : "/api/v1/users/" + this.modalUserId + "/peers";
        const res = await fetch(url, {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify(payload),
        });
        if (!res.ok) {
          const body = await res.text();
          throw new Error("HTTP " + res.status + (body ? " — " + body.slice(0, 200) : ""));
        }
        this.secret = await res.json();
        this.secretIsReshow = false;
        this.modalMode = "secret";
        // Tell the host view to reload its list. The view also gets an emit
        // for cases where it wants to do something extra.
        if (typeof this.onPeerCreated === "function") {
          this.onPeerCreated({ userId: this.modalUserId, peer: this.secret.peer });
        }
        this.$emit("peer-created", { userId: this.modalUserId, peer: this.secret.peer });
      } catch (e) {
        this.peerError = t("peers.error_create", { error: e.message });
      } finally {
        this.creatingPeer = false;
      }
    },

    /** True only where the host view wired the two hooks up. UsersView edits
     *  peers through the same dialog but has no list to disable or delete
     *  from, so it simply does not show them. */
    peerActionsAvailable() {
      return typeof this.onPeerToggleEnabled === "function"
          && typeof this.onPeerDelete === "function";
    },
    modalToggleEnabled() {
      const peer = this.editPeerRef;
      this.closeModal();
      // Through the host's own method, not a fetch of our own: disabling asks
      // for an optional reason that lands in the audit log, and reimplementing
      // that here would quietly drop it.
      this.onPeerToggleEnabled(peer);
    },
    modalDeletePeer() {
      const peer = this.editPeerRef;
      this.closeModal();
      this.onPeerDelete(peer);
    },
    async openEditPeer(peer) {
      this.modalMode = "edit";
      if (peer.edgeHubId && this.edgeHubs.length === 0) await this.loadEdgeHubs();
      // `?? null` so the select's "no user" option matches: an unassigned peer
      // comes back from the API with userId absent, not empty-string.
      this.modalUserId = peer.userId ?? null;
      this.editOriginalUserId = peer.userId ?? null;
      this.editPeerId = peer.id;
      this.editOriginalIps = [peer.assignedIp || "", peer.assignedIpv6 || ""].join();
      this.editOriginalCidrs = peer.siteAllowedCidrs || null;
      this.editOriginalType = peer.type || "client";
      // Leer für einen Peer am Zentral-Hub: dann ist nichts zu erklären, und
      // das Feld bleibt weg statt „Zentral-Hub (nicht änderbar)" zu zeigen.
      this.editHubLabel = this.edgeHubName(peer.edgeHubId);
      this.editMoveToHub = "";
      if (!peer.edgeHubId) this.loadGatewayNetworks(peer.id);
      // peers-actions-in-dialog: the row only carries "edit" and "QR/.conf"
      // now; disabling and deleting live in here and need the peer itself.
      this.editPeerRef = peer;
      this.editPeerPublicKey = peer.publicKey;
      this.editPeerKeyRotatedAt = peer.keyRotatedAt || null;
      this.editPeerPskRotatedAt = peer.pskRotatedAt || null;
      this.keyRotateArmed = false;
      this.newPeer = { name: peer.name, assignedIp: peer.assignedIp || "", assignedIpv6: peer.assignedIpv6 || "" };
      this.peerType = peer.type || "client";
      this.deviceType = peer.deviceType || "laptop";
      this.isRoadwarrior = !!peer.isRoadwarrior;
      this.siteAllowedCidrs = peer.siteAllowedCidrs || "";
      this.siteLat = peer.lat ?? "";
      this.siteLng = peer.lng ?? "";
      this.siteLocationLabel = peer.locationLabel || "";
      this.editHasPsk = !!peer.hasPresharedKey;
      this.editMtu = peer.mtu || null;
      // `?? null` (not `|| null`): 0 is a valid "keepalive off for this peer" value.
      this.editKeepalive = peer.persistentKeepalive ?? null;
      this.editIncludeDns = peer.includeDns !== false;
      this.pskAction = null;
      this.pskSyncing = false;
      this.pskSyncResult = null;
      this.peerError = null;
      this.secret = null;
      this.secretIsReshow = false;

      // validUntil (#10/#47): peer.validUntil is a full ISO instant; the date
      // input only needs the YYYY-MM-DD part.
      this.editValidUntil = peer.validUntil ? peer.validUntil.slice(0, 10) : "";

      // Recurring schedule (#47) — separate resource, loaded best-effort so a
      // slow/failed fetch doesn't block the rest of the edit form from opening.
      this.editScheduleEnabled = false;
      this.editScheduleWeekdayMask = 0;
      this.editScheduleFrom = "08:00";
      this.editScheduleTo = "18:00";
      this.editScheduleError = null;
      this.editScheduleLoading = true;
      try {
        const res = await fetch("/api/v1/peers/" + peer.id + "/schedule");
        if (res.ok) {
          const s = await res.json();
          // Guard: the admin could have closed/switched peers before this resolved.
          if (this.modalMode === "edit" && this.editPeerId === peer.id) {
            this.editScheduleEnabled = true;
            this.editScheduleWeekdayMask = s.weekdayMask;
            this.editScheduleFrom = s.activeFrom.slice(0, 5);
            this.editScheduleTo = s.activeTo.slice(0, 5);
          }
        }
        // 404 = no schedule set — editScheduleEnabled stays false, already the default.
      } catch {
        // best-effort — admin can still set a new schedule even if the load failed
      } finally {
        this.editScheduleLoading = false;
      }
    },

    toggleEditScheduleWeekday(bit) {
      this.editScheduleWeekdayMask ^= bit;
    },

    async submitEditPeer() {
      if (!this.newPeer.name || !this.hasPeerAddress() || !this.editPeerId) return;

      const payload = {
        name: this.newPeer.name,
        // "" removes the IPv4 address; leaving the field out would keep it.
        assignedIp: this.newPeer.assignedIp.trim(),
        assignedIpv6: this.newPeer.assignedIpv6.trim() || null,
        deviceType: this.peerType === "client" ? (this.deviceType || null) : null,
        isRoadwarrior: this.isRoadwarrior,
        presharedKeyAction: this.pskAction || null,
        mtu: this.editMtu || null,
        // Keep an explicit 0 (= keepalive off); only an empty field means "defer to global".
        persistentKeepalive: (this.editKeepalive === "" || this.editKeepalive === null
          || this.editKeepalive === undefined || Number.isNaN(this.editKeepalive))
          ? null : this.editKeepalive,
        includeDns: this.editIncludeDns,
        type: this.peerType,
        // "" unassigns, an id assigns; null (site) leaves the field alone,
        // because the type switch to site already clears the owner server-side
        // and sending an id alongside type='site' is rejected.
        userId: this.peerType === "site" ? null : (this.modalUserId || ""),
        // validUntil (#10/#47): the date input is date-only, expire at that
        // day's end (23:59:59 browser-local) rather than midnight-start, so
        // the whole selected day still counts as valid. `new Date("...")`
        // with no zone suffix parses as browser-local time; toISOString()
        // converts to the UTC instant the backend expects.
        validUntil: this.editValidUntil ? new Date(this.editValidUntil + "T23:59:59").toISOString() : null,
      };
      // peer-hub-move-to-edge: only sent when an edge was actually picked. A
      // peer that already dials an edge never reaches this field, and the
      // server refuses that direction regardless.
      if (this.editMoveToHub) {
        payload.edgeHubId = this.editMoveToHub;
      }
      if (this.peerType === "site") {
        if (!this.siteAllowedCidrs.trim()) {
          this.peerError = t("peer.err_site_cidr");
          return;
        }
        payload.siteAllowedCidrs = this.siteAllowedCidrs.trim();
        payload.lat = this.siteLat !== "" ? parseFloat(this.siteLat) : null;
        payload.lng = this.siteLng !== "" ? parseFloat(this.siteLng) : null;
        payload.locationLabel = this.siteLocationLabel.trim() || null;
      }

      // Did anything wire-relevant change? If so we'll auto-open the secret
      // view after persist so the admin can hand the updated .conf to the user.
      const ipChanged = [this.newPeer.assignedIp.trim(), this.newPeer.assignedIpv6.trim()].join() !== this.editOriginalIps;
      const normalisedCidrs = this.peerType === "site"
          ? this.siteAllowedCidrs.trim().replace(/\s*,\s*/g, ", ")
          : null;
      const cidrsChanged = (this.editOriginalCidrs || null) !== (normalisedCidrs || null);
      const pskChanged = this.pskAction === "rotate" || this.pskAction === "remove";
      // A move changes the whole [Peer] block — endpoint, server key, routed
      // networks, resolver — so the device needs its configuration again, the
      // same reason an address change reshows it.
      const hubChanged = !!this.editMoveToHub;
      const shouldReshow = ipChanged || cidrsChanged || pskChanged || hubChanged;

      this.creatingPeer = true;
      this.peerError = null;
      try {
        const res = await fetch("/api/v1/peers/" + this.editPeerId, {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify(payload),
        });
        if (!res.ok) {
          const body = await res.text();
          throw new Error("HTTP " + res.status + (body ? " — " + body.slice(0, 200) : ""));
        }
        const updated = await res.json();

        // Recurring schedule (#47) — separate resource from the peer itself,
        // saved alongside in the same submit so the admin only sees one form.
        this.editScheduleError = null;
        try {
          if (this.editScheduleEnabled) {
            const schedRes = await fetch("/api/v1/peers/" + this.editPeerId + "/schedule", {
              method: "PUT",
              headers: { "content-type": "application/json" },
              body: JSON.stringify({
                weekdayMask: this.editScheduleWeekdayMask,
                activeFrom: this.editScheduleFrom,
                activeTo: this.editScheduleTo,
              }),
            });
            if (!schedRes.ok) {
              const body = await schedRes.text();
              throw new Error("HTTP " + schedRes.status + (body ? " — " + body.slice(0, 200) : ""));
            }
          } else {
            await fetch("/api/v1/peers/" + this.editPeerId + "/schedule", { method: "DELETE" });
          }
        } catch (e) {
          // Peer itself already saved successfully — surface the schedule
          // failure separately rather than rolling back or blocking the rest
          // of the flow (e.g. the reshow dialog below).
          this.editScheduleError = t("peer.schedule_error", { error: e.message });
        }

        if (typeof this.onPeerUpdated === "function") {
          this.onPeerUpdated({ peer: updated.peer });
        }
        this.$emit("peer-updated", { peer: updated.peer });

        if (this.editScheduleError) {
          // Stay on the edit form so the schedule error is visible rather
          // than navigating away (reshow/close) over it — the peer fields
          // themselves did save successfully, only the schedule call failed.
        } else if (shouldReshow) {
          // Nudge the secret modal so the admin sees the new .conf for the
          // client to re-import. Treated as a reshow (no "key only visible
          // now" warning — the keypair didn't change).
          this.secret = updated;
          this.secretIsReshow = true;
          this.modalMode = "secret";
          // This transition bypasses closeModal(), so any armed-but-unconfirmed
          // rotate-key state from the edit modal must be cleared here too —
          // otherwise it leaks into the secret modal's own rotate-key callout.
          this.keyRotateArmed = false;
          this.keyRotating = false;
        } else {
          this.closeModal();
        }
      } catch (e) {
        this.peerError = t("peers.error_delete", { error: e.message });
      } finally {
        this.creatingPeer = false;
      }
    },

    async openReshow(userId, peerId) {
      // Page-level `error` (both consumers of this mixin, PeersView and
      // UsersView, already have one) — this can fail before any modal is
      // open, so there is nowhere else to show it yet.
      this.error = null;
      try {
        const res = await fetch("/api/v1/peers/" + peerId + "/conf");
        if (res.status === 409) {
          this.error = t("peer.err_key_unreadable");
          return;
        }
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.modalUserId = userId;
        this.secret = await res.json();
        this.secretIsReshow = true;
        this.modalMode = "secret";
      } catch (e) {
        this.error = t("myaccess.error_conf", { error: e.message });
      }
    },

    pasteSiteCoordinates(event) {
      const text = (event.clipboardData || window.clipboardData).getData("text").trim();
      const parts = text.split(/[,;\s]+/).map(s => s.trim()).filter(Boolean);
      if (parts.length >= 2) {
        const lat = parseFloat(parts[0]);
        const lng = parseFloat(parts[1]);
        if (!isNaN(lat) && !isNaN(lng)) {
          this.siteLat = lat;
          this.siteLng = lng;
          return;
        }
      }
      // Fallback: paste only into the lat field
      this.siteLat = text;
    },

    async syncPskFromWg() {
      this.pskSyncing = true;
      this.pskSyncResult = null;
      try {
        const res = await fetch(`/api/v1/peers/${this.editPeerId}/psk/sync-from-wg`, { method: 'POST' });
        if (res.ok) {
          const body = await res.json();
          this.pskSyncResult = body.imported ? 'found' : 'not_found';
          if (body.imported) this.editHasPsk = true;
        } else {
          this.pskSyncResult = 'error';
        }
      } catch {
        this.pskSyncResult = 'error';
      } finally {
        this.pskSyncing = false;
      }
    },

    async rotateKey(peerId) {
      this.keyRotating = true;
      this.peerError = null;
      try {
        const res = await fetch(`/api/v1/peers/${peerId}/rotate-key`, { method: "POST" });
        if (!res.ok) {
          const body = await res.text();
          throw new Error("HTTP " + res.status + (body ? " — " + body.slice(0, 200) : ""));
        }
        const updated = await res.json();
        if (typeof this.onPeerUpdated === "function") this.onPeerUpdated({ peer: updated.peer });
        this.$emit("peer-updated", { peer: updated.peer });
        // A genuinely new keypair — show it once, same as a fresh create,
        // not as a reshow (the old one is now permanently gone).
        this.secret = updated;
        this.secretIsReshow = false;
        this.modalMode = "secret";
        this.keyRotateArmed = false;
      } catch (e) {
        this.peerError = t("peer.key_rotate_error", { error: e.message });
      } finally {
        this.keyRotating = false;
      }
    },

    closeModal() {
      this.modalMode = null;
      this.secret = null;
      this.peerError = null;
      this.copyState = "idle";
      this.editPeerId = null;
      this.editOriginalIps = "";
      this.editOriginalCidrs = null;
      this.editPeerPublicKey = null;
      this.keyRotateArmed = false;
    },

    async copyConf() {
      if (!this.secret?.conf) return;
      try {
        await navigator.clipboard.writeText(this.secret.conf);
        this.copyState = "copied";
        setTimeout(() => (this.copyState = "idle"), 1500);
      } catch {
        this.copyState = "idle";
      }
    },

    downloadConf() {
      if (!this.secret?.conf) return;
      const blob = new Blob([this.secret.conf], { type: "text/plain" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = (this.secret.peer?.name || "peer").replace(/[^a-z0-9-_]/gi, "_") + ".conf";
      document.body.appendChild(a);
      a.click();
      a.remove();
      URL.revokeObjectURL(url);
    },

    // Applies the .conf-only options (MTU / keepalive / DNS) directly from the
    // reveal dialog and regenerates conf + QR in place — no need to leave this
    // view and go through the separate edit modal. Reuses the peer's current
    // name/IP/CIDRs/deviceType unchanged, so this never touches anything
    // enforcement-relevant (PeerService only re-applies wg state on an IP/CIDR/
    // PSK change, none of which happen here).
    async applySecretOptions() {
      if (!this.secret?.peer?.id) return;
      this.secretApplying = true;
      this.secretApplyError = null;
      try {
        const p = this.secret.peer;
        const payload = {
          name: p.name,
          assignedIp: p.assignedIp,
          assignedIpv6: p.assignedIpv6 || null,
          siteAllowedCidrs: p.siteAllowedCidrs || "",
          deviceType: p.deviceType || null,
          isRoadwarrior: !!p.isRoadwarrior,
          lat: p.lat ?? null,
          lng: p.lng ?? null,
          locationLabel: p.locationLabel || null,
          presharedKeyAction: null,
          mtu: this.secretEditMtu || null,
          // Keep an explicit 0 (= keepalive off); only an empty field means "defer to global".
          persistentKeepalive: (this.secretEditKeepalive === "" || this.secretEditKeepalive === null
            || this.secretEditKeepalive === undefined || Number.isNaN(this.secretEditKeepalive))
            ? null : this.secretEditKeepalive,
          includeDns: this.secretEditIncludeDns,
        };
        const res = await fetch("/api/v1/peers/" + p.id, {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify(payload),
        });
        if (!res.ok) {
          const body = await res.text();
          throw new Error("HTTP " + res.status + (body ? " — " + body.slice(0, 200) : ""));
        }
        const updated = await res.json();
        this.secret = updated;
        this.secretIsReshow = true;
        if (typeof this.onPeerUpdated === "function") {
          this.onPeerUpdated({ peer: updated.peer });
        }
        this.$emit("peer-updated", { peer: updated.peer });
      } catch (e) {
        this.secretApplyError = t("peer.secret_apply_error", { error: e.message });
      } finally {
        this.secretApplying = false;
      }
    },
  },
};

// Standalone modal template fragment — included in each view's template via
// string interpolation. Both views drop it in at the same indent.
export const peerModalTemplate = `
  <div v-if="modalMode" class="modal-backdrop" @click.self="closeModal">

    <div v-if="modalMode === 'create'" class="modal" role="dialog" aria-modal="true">
      <div class="modal-header">
        <h2>{{ t('peer.create_title') }}</h2>
        <button class="btn btn-ghost btn-sm" @click="closeModal">✕</button>
      </div>
      <form @submit.prevent="submitCreatePeer">
        <div class="modal-body">
          <div v-if="peerError" class="error-banner">{{ peerError }}</div>
          <div v-if="modalUserName && peerType !== 'site'" class="muted" style="margin-bottom: var(--space-3)">
            {{ t('peer.for') }} <strong style="color: var(--fg1); font-family: var(--font-sans)">{{ modalUserName }}</strong>
          </div>

          <fieldset class="key-mode" style="margin-bottom: var(--space-4)">
            <legend>{{ t('peer.type_label') }}</legend>
            <label class="key-mode-option" :style="users.length === 0 ? 'opacity:0.5; cursor:not-allowed' : ''">
              <input type="radio" v-model="peerType" value="client" :disabled="users.length === 0" />
              <div>
                <div class="key-mode-title">Client</div>
                <div class="key-mode-hint">{{ t('peer.type_client_hint') }}</div>
                <div v-if="users.length === 0" class="key-mode-hint" style="color: var(--accent)">{{ t('peer.no_users_hint') }}</div>
              </div>
            </label>
            <label class="key-mode-option">
              <input type="radio" v-model="peerType" value="site" />
              <div>
                <div class="key-mode-title">Site</div>
                <div class="key-mode-hint">{{ t('peer.type_site_hint') }}</div>
              </div>
            </label>
          </fieldset>

          <div v-if="peerType === 'client'" class="field" style="margin-bottom: var(--space-4)">
            <label>{{ t('peer.device_label') }}</label>
            <div class="peer-device-type-grid">
              <label v-for="opt in [
                {v:'laptop',  l:'Laptop'},
                {v:'desktop', l:'Desktop'},
                {v:'mobile',  l:'Smartphone'},
                {v:'tablet',  l:'Tablet'},
                {v:'server',  l:'Server'},
                {v:'other',   l:t('peer.device_other')},
              ]" :key="opt.v" class="peer-device-type-option" :class="{ active: deviceType === opt.v }">
                <input type="radio" :value="opt.v" v-model="deviceType" style="position:absolute;opacity:0;pointer-events:none" />
                <Icon :name="opt.v === 'other' ? 'peers' : opt.v" :size="18" />
                <span>{{ opt.l }}</span>
              </label>
            </div>
          </div>

          <div v-if="offeredEdgeHubs.length > 0" class="field" style="margin-bottom: var(--space-4)">
            <label for="peerEdgeHub">{{ t('peer.field_hub') }}</label>
            <select id="peerEdgeHub" class="input" v-model="edgeHubId">
              <option value="">{{ t('peer.hub_central') }}</option>
              <option v-for="e in offeredEdgeHubs" :key="e.id" :value="e.id">{{ e.name }}</option>
            </select>
            <div class="field-hint">{{ peerType === 'site' ? t('peer.field_hub_hint_site') : t('peer.field_hub_hint') }}</div>
          </div>

          <div class="field" style="margin-bottom: var(--space-4)">
            <label for="peerName">{{ peerType === 'site' ? t('peer.field_name_site') : t('peer.field_name') }}</label>
            <input id="peerName" class="input" v-model="newPeer.name" required maxlength="64" :placeholder="peerType === 'site' ? t('peer.field_name_ph_site') : t('peer.field_name_ph')" />
            <div class="field-hint">{{ t('peer.field_name_hint') }}</div>
          </div>

          <div v-if="!hubWithoutIpv4" class="field" style="margin-bottom: var(--space-4)">
            <label for="peerIp">{{ t('peer.field_ip') }}</label>
            <input id="peerIp" class="input mono" v-model="newPeer.assignedIp" :required="!newPeer.assignedIpv6.trim()" placeholder="10.8.0.20" />
            <div class="field-hint">{{ t('peer.field_ip_hint') }}</div>
          </div>

          <div class="field" style="margin-bottom: var(--space-4)">
            <label for="peerIpv6">{{ t('peer.field_ipv6') }}</label>
            <input id="peerIpv6" class="input mono" v-model="newPeer.assignedIpv6" :required="hubWithoutIpv4" placeholder="fd11::3" />
            <div class="field-hint">{{ t(hubWithoutIpv4 ? 'peer.field_ipv6_hint_only' : 'peer.field_ipv6_hint') }}</div>
          </div>

          <div v-if="peerType === 'site'" class="field" style="margin-bottom: var(--space-5)">
            <label for="siteCidrs">{{ t('peer.field_cidrs') }}</label>
            <textarea id="siteCidrs" class="textarea mono" rows="2" v-model="siteAllowedCidrs"
                      placeholder="192.168.50.0/24, 10.20.0.0/16" required></textarea>
            <div class="field-hint">{{ t('peer.field_cidrs_hint') }}</div>
          </div>

          <div v-if="peerType === 'site'" class="field" style="margin-bottom: var(--space-5)">
            <label>{{ t('peer.field_geo') }}</label>
            <div style="display: grid; grid-template-columns: 1fr 1fr; gap: var(--space-3)">
              <input class="input mono" v-model="siteLat" type="number" step="any" min="-90" max="90"
                :placeholder="t('peer.field_lat_ph')"
                @paste.prevent="pasteSiteCoordinates($event)" />
              <input class="input mono" v-model="siteLng" type="number" step="any" min="-180" max="180"
                :placeholder="t('peer.field_lng_ph')" />
            </div>
            <input class="input" v-model="siteLocationLabel" style="margin-top: var(--space-2)"
              :placeholder="t('peer.field_location_label_ph')" />
            <div class="field-hint">{{ t('peer.field_geo_hint') }}</div>
          </div>

          <fieldset class="key-mode">
            <legend>{{ t('peer.key_section') }}</legend>
            <p class="key-mode-hint" style="margin: 0 0 var(--space-3)">{{ t('peer.key_existing_peer_hint', { iface: hub.wgInterface }) }}</p>
            <label class="key-mode-option">
              <input type="radio" v-model="importMode" value="generate" />
              <div>
                <div class="key-mode-title">{{ t('peer.key_generate') }}</div>
                <div class="key-mode-hint">{{ t('peer.key_generate_hint') }}</div>
              </div>
            </label>
            <label class="key-mode-option">
              <input type="radio" v-model="importMode" value="public-only" />
              <div>
                <div class="key-mode-title">{{ t('peer.key_import') }} <span class="badge badge-success" style="margin-left: 6px">{{ t('peer.key_import_badge') }}</span></div>
                <div class="key-mode-hint">{{ t('peer.key_import_hint') }}</div>
              </div>
            </label>
            <label class="key-mode-option">
              <input type="radio" v-model="importMode" value="both" />
              <div>
                <div class="key-mode-title">{{ t('peer.key_both') }}</div>
                <div class="key-mode-hint">{{ t('peer.key_both_hint') }} <code>wg pubkey</code>.</div>
              </div>
            </label>
          </fieldset>

          <div v-if="importMode !== 'generate'" class="field" style="margin-top: var(--space-4)">
            <label for="importPub">{{ t('peer.field_pubkey') }}</label>
            <input id="importPub" class="input mono" v-model="importPublicKey" required :placeholder="t('peer.field_pubkey_ph')" />
          </div>
          <div v-if="importMode === 'both'" class="field" style="margin-top: var(--space-3)">
            <label for="importPriv">Private Key</label>
            <input id="importPriv" class="input mono" v-model="importPrivateKey" required :placeholder="t('peer.field_pubkey_ph')" />
            <div class="field-hint">{{ t('peer.field_privkey_hint') }}</div>
          </div>

          <label class="key-mode-option" style="margin-top: var(--space-4); cursor: pointer">
            <input type="checkbox" v-model="generatePresharedKey" style="flex-shrink:0" />
            <div>
              <div class="key-mode-title">{{ t('peer.psk_enable') }}</div>
              <div class="key-mode-hint">{{ t('peer.psk_enable_hint') }}</div>
            </div>
          </label>
        </div>
        <div class="modal-footer">
          <button type="button" class="btn btn-ghost" @click="closeModal">{{ t('peer.btn_cancel') }}</button>
          <button type="submit" class="btn btn-primary" :disabled="creatingPeer">
            {{ creatingPeer ? t('peer.btn_creating') : t('peer.btn_create') }}
          </button>
        </div>
      </form>
    </div>

    <div v-else-if="modalMode === 'edit'" class="modal" role="dialog" aria-modal="true">
      <div class="modal-header">
        <h2>{{ t('peer.edit_title') }}</h2>
        <button class="btn btn-ghost btn-sm" @click="closeModal">✕</button>
      </div>
      <form @submit.prevent="submitEditPeer">
        <div class="modal-body">
          <div v-if="peerError" class="error-banner">{{ peerError }}</div>


          <fieldset class="key-mode" style="margin-bottom: var(--space-4)">
            <legend>{{ t('peer.type_label') }}</legend>
            <label class="key-mode-option">
              <input type="radio" v-model="peerType" value="client" />
              <div>
                <div class="key-mode-title">Client</div>
                <div class="key-mode-hint">{{ t('peer.type_client_hint') }}</div>
              </div>
            </label>
            <label class="key-mode-option">
              <input type="radio" v-model="peerType" value="site" />
              <div>
                <div class="key-mode-title">Site</div>
                <div class="key-mode-hint">{{ t('peer.type_site_hint') }}</div>
              </div>
            </label>
          </fieldset>

          <div v-if="peerType !== editOriginalType" class="callout callout-warning" style="margin-bottom: var(--space-4)">
            {{ peerType === 'site' ? t('peer.type_switch_to_site') : t('peer.type_switch_to_client') }}
          </div>

          <div v-if="peerType === 'client'" class="field" style="margin-bottom: var(--space-4)">
            <label for="editOwner">{{ t('peer.owner_label') }}</label>
            <select id="editOwner" class="select" v-model="modalUserId">
              <option :value="null">{{ t('peer.owner_none') }}</option>
              <option v-for="u in users" :key="u.id" :value="u.id">{{ u.name }} ({{ u.email }})</option>
            </select>
            <div class="field-hint">{{ t('peer.owner_hint') }}</div>
          </div>

          <!-- peer-hub-move-to-edge: a peer already at an edge stays fixed —
               the hub cannot revoke it there, so offering the move would
               promise something it cannot keep. A central peer may be sent to
               an edge, which is the direction an admin reaches for first. -->
          <div v-if="editHubLabel" class="field" style="margin-bottom: var(--space-4)">
            <label>{{ t('peer.field_hub') }}</label>
            <input class="input" :value="editHubLabel" readonly />
            <div class="field-hint">{{ t('peer.field_hub_fixed_hint') }}</div>
          </div>
          <div v-else-if="offeredEdgeHubs.length > 0" class="field" style="margin-bottom: var(--space-4)">
            <label for="peerEditHub">{{ t('peer.field_hub') }}</label>
            <select id="peerEditHub" class="select" v-model="editMoveToHub">
              <option value="">{{ t('peer.hub_central') }}</option>
              <option v-for="e in offeredEdgeHubs" :key="e.id" :value="e.id">{{ e.name }}</option>
            </select>
            <div class="field-hint">{{ peerType === 'site' ? t('peer.field_hub_move_hint_site') : t('peer.field_hub_move_hint') }}</div>
          </div>
          <div v-if="editMoveToHub" class="callout callout-warning" style="margin-bottom: var(--space-4)">
            <div>
              <div>{{ t(peerType === 'site' ? 'peer.hub_move_warning_site' : 'peer.hub_move_warning', { name: edgeHubName(editMoveToHub) }) }}</div>
              <div v-if="editGatewayNetworks === null" style="margin-top: var(--space-2)">{{ t('peer.hub_move_networks_unknown') }}</div>
              <div v-else-if="editGatewayNetworks.length" style="margin-top: var(--space-2)">
                {{ t('peer.hub_move_networks', { networks: editGatewayNetworks.join(', ') }) }}
              </div>
            </div>
          </div>

          <div v-if="peerType === 'client' && modalUserId !== editOriginalUserId"
               class="callout callout-warning" style="margin-bottom: var(--space-4)">
            {{ modalUserId ? t('peer.owner_changed') : t('peer.owner_cleared') }}
          </div>

          <div v-if="peerType === 'client'" class="field" style="margin-bottom: var(--space-4)">
            <label>{{ t('peer.device_label') }}</label>
            <div class="peer-device-type-grid">
              <label v-for="opt in [
                {v:'laptop',  l:'Laptop'},
                {v:'desktop', l:'Desktop'},
                {v:'mobile',  l:'Smartphone'},
                {v:'tablet',  l:'Tablet'},
                {v:'server',  l:'Server'},
                {v:'other',   l:t('peer.device_other')},
              ]" :key="opt.v" class="peer-device-type-option" :class="{ active: deviceType === opt.v }">
                <input type="radio" :value="opt.v" v-model="deviceType" style="position:absolute;opacity:0;pointer-events:none" />
                <Icon :name="opt.v === 'other' ? 'peers' : opt.v" :size="18" />
                <span>{{ opt.l }}</span>
              </label>
            </div>
          </div>

          <div v-if="peerType === 'client'" class="field" style="margin-bottom: var(--space-4)">
            <label style="display: flex; align-items: center; gap: var(--space-2); font-weight: normal">
              <input type="checkbox" v-model="isRoadwarrior" style="width: 16px; height: 16px; accent-color: var(--accent); margin: 0" />
              {{ t('peer.roadwarrior_label') }}
            </label>
          </div>

          <div class="field" style="margin-bottom: var(--space-4)">
            <label for="editName">{{ peerType === 'site' ? t('peer.field_name_site') : t('peer.field_name') }}</label>
            <input id="editName" class="input" v-model="newPeer.name" required maxlength="64" />
          </div>

          <div class="field" style="margin-bottom: var(--space-4)">
            <label for="editIp">{{ t('peer.field_ip') }}</label>
            <input id="editIp" class="input mono" v-model="newPeer.assignedIp" :required="!newPeer.assignedIpv6.trim()" />
            <div class="field-hint">{{ t('peer.field_ip_hint_edit') }}</div>
          </div>

          <div class="field" style="margin-bottom: var(--space-4)">
            <label for="editIpv6">{{ t('peer.field_ipv6') }}</label>
            <input id="editIpv6" class="input mono" v-model="newPeer.assignedIpv6" placeholder="fd11::3" />
            <div class="field-hint">{{ t('peer.field_ipv6_hint_edit') }}</div>
          </div>

          <div v-if="peerType === 'site'" class="field" style="margin-bottom: var(--space-4)">
            <label for="editCidrs">{{ t('peer.field_cidrs') }}</label>
            <textarea id="editCidrs" class="textarea mono" rows="2" v-model="siteAllowedCidrs" required></textarea>
            <div class="field-hint">{{ t('peer.field_cidrs_hint') }}</div>
          </div>

          <div v-if="peerType === 'site'" class="field" style="margin-bottom: var(--space-4)">
            <label>{{ t('peer.field_geo') }}</label>
            <div style="display: grid; grid-template-columns: 1fr 1fr; gap: var(--space-3)">
              <input class="input mono" v-model="siteLat" type="number" step="any" min="-90" max="90"
                :placeholder="t('peer.field_lat_ph')"
                @paste.prevent="pasteSiteCoordinates($event)" />
              <input class="input mono" v-model="siteLng" type="number" step="any" min="-180" max="180"
                :placeholder="t('peer.field_lng_ph')" />
            </div>
            <input class="input" v-model="siteLocationLabel" style="margin-top: var(--space-2)"
              :placeholder="t('peer.field_location_label_ph')" />
            <div class="field-hint">{{ t('peer.field_geo_hint') }}</div>
          </div>

          <div class="field">
            <label>{{ t('peer.field_pubkey') }} <span class="muted" style="font-family: var(--font-sans); text-transform: none; letter-spacing: 0">{{ t('peer.field_pubkey_ro') }}</span></label>
            <input class="input mono" :value="editPeerPublicKey" readonly />
            <div class="field-hint">{{ t('peer.field_pubkey_hint') }}</div>
          </div>

          <div class="field" style="margin-top: var(--space-4)">
            <label>{{ t('peer.field_key_rotate') }}</label>
            <div style="display:flex; align-items:center; gap: var(--space-3); flex-wrap:wrap">
              <span v-if="editPeerKeyRotatedAt" class="muted" style="font-size: var(--text-sm)">{{ t('peer.key_rotated_at', { date: formatDate(editPeerKeyRotatedAt) }) }}</span>
              <span v-else class="muted" style="font-size: var(--text-sm)">{{ t('peer.key_never_rotated') }}</span>
              <button type="button" class="btn btn-ghost btn-sm"
                      :class="{ 'btn-secondary': keyRotateArmed }"
                      @click="keyRotateArmed = true">{{ t('peer.key_rotate_btn') }}</button>
            </div>
            <div v-if="keyRotateArmed" class="callout callout-warning" style="margin-top: var(--space-2)">
              <div style="display:flex; align-items:center; justify-content:space-between; gap: var(--space-3)">
                <div>{{ t('peer.key_rotate_warn') }}</div>
                <div style="display:flex; gap: var(--space-2); flex-shrink:0">
                  <button type="button" class="btn btn-ghost btn-sm" @click="keyRotateArmed = false">{{ t('peer.psk_cancel') }}</button>
                  <button type="button" class="btn btn-danger btn-sm" :disabled="keyRotating" @click="rotateKey(editPeerId)">
                    {{ keyRotating ? t('peer.secret_applying') : t('peer.key_rotate_confirm') }}
                  </button>
                </div>
              </div>
            </div>
            <div class="field-hint">{{ t('peer.key_rotate_hint') }}</div>
          </div>

          <div class="field" style="margin-top: var(--space-4)">
            <label>Preshared Key</label>
            <div v-if="editHasPsk" style="display:flex; align-items:center; gap: var(--space-3); flex-wrap:wrap">
              <span class="badge badge-success" style="flex-shrink:0">{{ t('peer.psk_active') }}</span>
              <button type="button" class="btn btn-ghost btn-sm"
                      :class="{ 'btn-secondary': pskAction === 'rotate' }"
                      @click="pskAction = 'rotate'">{{ t('peer.psk_regenerate') }}</button>
              <button type="button" class="btn btn-ghost btn-sm"
                      :class="{ 'btn-danger': pskAction === 'remove' }"
                      @click="pskAction = 'remove'">{{ t('peer.psk_remove') }}</button>
            </div>
            <div v-else style="display:flex; align-items:center; gap: var(--space-3); flex-wrap:wrap">
              <span class="muted" style="font-size: var(--text-sm)">{{ t('peer.psk_not_set') }}</span>
              <button type="button" class="btn btn-ghost btn-sm"
                      :class="{ 'btn-secondary': pskAction === 'rotate' }"
                      @click="pskAction = 'rotate'">{{ t('peer.psk_regenerate') }}</button>
              <button type="button" class="btn btn-ghost btn-sm"
                      :disabled="pskSyncing"
                      @click="syncPskFromWg">{{ pskSyncing ? '…' : t('peer.psk_read_wg') }}</button>
              <span v-if="pskSyncResult === 'found'" class="badge badge-success">{{ t('peer.psk_imported') }}</span>
              <span v-if="pskSyncResult === 'not_found'" class="muted" style="font-size:var(--text-sm)">{{ t('peer.psk_none_in_wg') }}</span>
              <span v-if="pskSyncResult === 'error'" class="badge badge-danger">{{ t('peer.psk_error') }}</span>
            </div>
            <!-- A pending rotate/remove is armed, not yet saved — Regenerate/Remove no
                 longer toggle off on a second click (a user clicking twice to "make
                 sure" was silently disarming their own change instead), so Cancel is
                 the one, clearly-labeled way back out. -->
            <div v-if="pskAction" class="callout callout-warning" style="margin-top: var(--space-2)">
              <div style="display:flex; align-items:center; justify-content:space-between; gap: var(--space-3)">
                <div v-if="pskAction === 'rotate'">{{ t('peer.psk_rotate_warn') }}</div>
                <div v-else>{{ t('peer.psk_remove_warn') }}</div>
                <button type="button" class="btn btn-ghost btn-sm" style="flex-shrink:0" @click="pskAction = null">{{ t('peer.psk_cancel') }}</button>
              </div>
            </div>
            <div class="field-hint">{{ t('peer.psk_hint') }}</div>
            <div v-if="editPeerPskRotatedAt" class="field-hint">{{ t('peer.psk_rotated_at', { date: formatDate(editPeerPskRotatedAt) }) }}</div>
          </div>

          <div class="field" style="margin-top: var(--space-4)">
            <label>{{ t('peer.field_mtu') }}</label>
            <div style="display:flex; align-items:center; gap: var(--space-3); flex-wrap:wrap">
              <input type="number" class="input mono" v-model.number="editMtu"
                     min="576" max="65535" :placeholder="t('peer.field_mtu_ph')"
                     style="width: 160px" />
              <span style="font-size:var(--text-sm); color:var(--fg3)">{{ t('mtu.preset_label') }}</span>
              <button type="button" class="btn btn-ghost btn-sm" :class="{ 'btn-secondary': editMtu === 1420 }" @click="editMtu = 1420">1420</button>
              <button type="button" class="btn btn-ghost btn-sm" :class="{ 'btn-secondary': editMtu === 1392 }" @click="editMtu = 1392">1392</button>
              <button type="button" class="btn btn-ghost btn-sm" :class="{ 'btn-secondary': editMtu === 1280 }" @click="editMtu = 1280">1280</button>
            </div>
            <div class="field-hint" style="line-height:1.5; margin-top:var(--space-2)">
              <div>{{ t('mtu.hint_intro') }}</div>
              <div><strong class="mono">1420</strong> — {{ t('mtu.v1420') }}</div>
              <div><strong class="mono">1392</strong> — {{ t('mtu.v1392') }}</div>
              <div><strong class="mono">1280</strong> — {{ t('mtu.v1280') }}</div>
            </div>
          </div>

          <div class="field" style="margin-top: var(--space-4)">
            <label>{{ t('peer.field_keepalive') }}</label>
            <input type="number" class="input mono" v-model.number="editKeepalive"
                   min="0" max="65535" :placeholder="t('peer.field_keepalive_ph')"
                   style="width: 200px" />
            <div class="field-hint">{{ t('peer.field_keepalive_hint') }}</div>
          </div>

          <div class="field" style="margin-top: var(--space-4)">
            <label style="display:inline-flex; align-items:center; gap:var(--space-2); cursor:pointer; user-select:none; font-family:var(--font-sans); font-size:var(--text-sm); color:var(--fg1); font-weight:500; text-transform:none; letter-spacing:0">
              <input type="checkbox" v-model="editIncludeDns" style="width:16px; height:16px; accent-color:var(--accent); margin:0" />
              <span>{{ t('peer.field_include_dns') }}</span>
            </label>
            <div class="field-hint">{{ t('peer.field_include_dns_hint') }}</div>
          </div>

          <!-- Peer-Scheduler (#47/#10): one-time expiry + recurring weekly window. -->
          <div class="field" style="margin-top: var(--space-4)">
            <label>{{ t('peer.field_valid_until') }}</label>
            <input type="date" class="input mono" v-model="editValidUntil" style="width: 200px" />
            <div class="field-hint">{{ t('peer.field_valid_until_hint') }}</div>
          </div>

          <div class="field" style="margin-top: var(--space-4)">
            <label style="display:inline-flex; align-items:center; gap:var(--space-2); cursor:pointer; user-select:none; font-family:var(--font-sans); font-size:var(--text-sm); color:var(--fg1); font-weight:500; text-transform:none; letter-spacing:0">
              <input type="checkbox" v-model="editScheduleEnabled" :disabled="editScheduleLoading" style="width:16px; height:16px; accent-color:var(--accent); margin:0" />
              <span>{{ t('peer.field_schedule_enable') }}</span>
            </label>
            <div class="field-hint">{{ t('peer.field_schedule_hint') }}</div>

            <div v-if="editScheduleEnabled" style="margin-top: var(--space-3); display:flex; flex-direction:column; gap:var(--space-3)">
              <div style="display:flex; gap:4px; flex-wrap:wrap">
                <button v-for="d in [
                    { bit: 1, key: 'peer.weekday_mon' }, { bit: 2, key: 'peer.weekday_tue' },
                    { bit: 4, key: 'peer.weekday_wed' }, { bit: 8, key: 'peer.weekday_thu' },
                    { bit: 16, key: 'peer.weekday_fri' }, { bit: 32, key: 'peer.weekday_sat' },
                    { bit: 64, key: 'peer.weekday_sun' },
                  ]" :key="d.bit" type="button" class="btn btn-sm"
                  :class="(editScheduleWeekdayMask & d.bit) ? 'btn-secondary' : 'btn-ghost'"
                  @click="toggleEditScheduleWeekday(d.bit)">{{ t(d.key) }}</button>
              </div>
              <div style="display:flex; gap:var(--space-3); align-items:center">
                <input type="time" class="input mono" v-model="editScheduleFrom" style="width: 140px" />
                <span class="muted">{{ t('peer.schedule_to') }}</span>
                <input type="time" class="input mono" v-model="editScheduleTo" style="width: 140px" />
              </div>
              <div class="field-hint">{{ t('peer.field_schedule_time_hint') }}</div>
            </div>
            <div v-if="editScheduleError" class="error-banner" style="margin-top: var(--space-3)">{{ editScheduleError }}</div>
          </div>
        </div>
        <div class="modal-footer">
          <!-- peers-actions-in-dialog: moved out of the table row, which could
               not hold four labelled buttons without wrapping. They sit left,
               away from the primary action, and each still goes through the
               host's own flow — the disable prompt for a reason included. -->
          <div v-if="peerActionsAvailable()" style="margin-right: auto; display: flex; gap: var(--space-2)">
            <button type="button" class="btn btn-ghost btn-sm" @click="modalToggleEnabled">
              <Icon :name="editPeerRef && editPeerRef.enabled ? 'pause-circle' : 'play-circle'" :size="13" />
              {{ editPeerRef && editPeerRef.enabled ? t('peers.btn_disable') : t('peers.btn_enable') }}
            </button>
            <button type="button" class="btn btn-ghost btn-sm" @click="modalDeletePeer">
              <Icon name="trash" :size="13" />{{ t('peers.btn_delete') }}
            </button>
          </div>
          <button type="button" class="btn btn-ghost" @click="closeModal">{{ t('peer.btn_cancel') }}</button>
          <button type="submit" class="btn btn-primary" :disabled="creatingPeer">
            {{ creatingPeer ? t('peer.btn_saving') : t('peer.btn_save') }}
          </button>
        </div>
      </form>
    </div>

    <div v-else-if="modalMode === 'secret' && secret" class="modal modal-xl">
      <div class="modal-header">
        <h2>{{ secretIsReshow ? t('peer.secret_title_re') : t('peer.secret_title_new') }} — {{ secret.peer?.name }}</h2>
        <button class="btn btn-ghost btn-sm" @click="closeModal">✕</button>
      </div>
      <div class="modal-body">
        <div v-if="!secretIsReshow && secret.privateKey && retention === 'never'" class="callout callout-warning">
          <div>
            <strong>{{ t('peer.warn_once') }}</strong>
            {{ t('peer.warn_once_desc') }}
          </div>
        </div>
        <div v-else-if="!secretIsReshow && secret.privateKey && retention === 'plaintext'" class="callout callout-info">
          <div>
            {{ t('peer.warn_plaintext') }}
          </div>
        </div>
        <div v-else-if="!secretIsReshow && secret.privateKey && retention === 'encrypted'" class="callout callout-info">
          <div>
            {{ t('peer.warn_encrypted') }}
          </div>
        </div>
        <div v-else-if="!secretIsReshow && !secret.privateKey" class="callout callout-info">
          <div>
            {{ t('peer.secret_imported_a') }}<code>PrivateKey</code>{{ t('peer.secret_imported_b') }}
          </div>
        </div>
        <div v-else-if="secretIsReshow && secret.privateKey" class="callout callout-info">
          <div>
            {{ t('peer.warn_reshow') }}
          </div>
        </div>
        <div v-else class="callout callout-warning">
          <div>
            <div>
              <strong>{{ t('peer.warn_no_key') }}</strong>
              {{ t('peer.secret_no_key_a') }}<strong>never</strong>{{ t('peer.secret_no_key_b') }}<code>PrivateKey</code>{{ t('peer.secret_no_key_c') }}
            </div>
            <div v-if="!keyRotateArmed" style="margin-top: var(--space-3)">
              <button type="button" class="btn btn-secondary btn-sm" @click="keyRotateArmed = true">{{ t('peer.key_rotate_btn') }}</button>
            </div>
            <div v-else style="margin-top: var(--space-3); display:flex; align-items:center; justify-content:space-between; gap: var(--space-3)">
              <div>{{ t('peer.key_rotate_warn') }}</div>
              <div style="display:flex; gap: var(--space-2); flex-shrink:0">
                <button type="button" class="btn btn-ghost btn-sm" @click="keyRotateArmed = false">{{ t('peer.psk_cancel') }}</button>
                <button type="button" class="btn btn-danger btn-sm" :disabled="keyRotating" @click="rotateKey(secret.peer?.id)">
                  {{ keyRotating ? t('peer.secret_applying') : t('peer.key_rotate_confirm') }}
                </button>
              </div>
            </div>
          </div>
        </div>

        <div class="secret-block" :class="{ 'secret-block-no-qr': !secret.qrPngBase64 }">
          <div v-if="secret.qrPngBase64" class="qr">
            <img :src="secret.qrPngBase64" :alt="t('peer.qr_alt')" />
          </div>
          <div>
            <div class="field" style="margin-bottom: var(--space-3)">
              <label>{{ t('peer.field_ip_key') }}</label>
              <div v-if="secret.peer?.assignedIp" class="mono" style="font-size: var(--text-sm)">{{ secret.peer.assignedIp }}</div>
              <div v-if="secret.peer?.assignedIpv6" class="mono" style="font-size: var(--text-sm)">{{ secret.peer.assignedIpv6 }}</div>
              <div class="mono" style="font-size: var(--text-xs); color: var(--fg3); word-break: break-all">
                {{ secret.peer?.publicKey }}
              </div>
            </div>
            <pre class="conf-block">{{ secret.conf }}</pre>

            <div style="margin-top: var(--space-4); padding-top: var(--space-4); border-top: 1px solid var(--border)">
              <div style="display: flex; flex-wrap: wrap; gap: var(--space-4); align-items: flex-end">
                <div class="field" style="margin: 0">
                  <label>{{ t('peer.field_mtu') }}</label>
                  <div style="display:flex; align-items:center; gap: var(--space-2); flex-wrap:wrap">
                    <input type="number" class="input mono" v-model.number="secretEditMtu"
                           min="576" max="65535" :placeholder="t('peer.field_mtu_ph')"
                           style="width: 140px" />
                    <button type="button" class="btn btn-ghost btn-sm" :class="{ 'btn-secondary': secretEditMtu === 1420 }" @click="secretEditMtu = 1420">1420</button>
                    <button type="button" class="btn btn-ghost btn-sm" :class="{ 'btn-secondary': secretEditMtu === 1392 }" @click="secretEditMtu = 1392">1392</button>
                    <button type="button" class="btn btn-ghost btn-sm" :class="{ 'btn-secondary': secretEditMtu === 1280 }" @click="secretEditMtu = 1280">1280</button>
                  </div>
                </div>
                <div class="field" style="margin: 0">
                  <label>{{ t('peer.field_keepalive') }}</label>
                  <input type="number" class="input mono" v-model.number="secretEditKeepalive"
                         min="0" max="65535" :placeholder="t('peer.field_keepalive_ph')"
                         style="width: 160px" />
                </div>
                <label style="display:inline-flex; align-items:center; gap:var(--space-2); cursor:pointer; user-select:none; font-family:var(--font-sans); font-size:var(--text-sm); color:var(--fg1); font-weight:500; text-transform:none; letter-spacing:0; padding-bottom: 9px">
                  <input type="checkbox" v-model="secretEditIncludeDns" style="width:16px; height:16px; accent-color:var(--accent); margin:0" />
                  <span>{{ t('peer.field_include_dns') }}</span>
                </label>
                <button type="button" class="btn btn-secondary btn-sm" :disabled="secretApplying" @click="applySecretOptions">
                  {{ secretApplying ? t('peer.secret_applying') : t('peer.secret_apply_btn') }}
                </button>
              </div>
              <div class="field-hint" style="line-height:1.5; margin-top: var(--space-2)">
                <div>{{ t('mtu.hint_intro') }}</div>
                <div><strong class="mono">1420</strong> — {{ t('mtu.v1420') }}</div>
                <div><strong class="mono">1392</strong> — {{ t('mtu.v1392') }}</div>
                <div><strong class="mono">1280</strong> — {{ t('mtu.v1280') }}</div>
              </div>
              <div class="field-hint" style="margin-top: var(--space-2)">{{ t('peer.secret_options_hint') }}</div>
              <div v-if="secretApplyError" class="callout callout-warning" style="margin-top: var(--space-2)">{{ secretApplyError }}</div>
            </div>
          </div>
        </div>
      </div>
      <div class="modal-footer">
        <button class="btn btn-ghost" @click="copyConf">
          <Icon :name="copyState === 'copied' ? 'check' : 'copy'" :size="16" />
          <span>{{ copyState === "copied" ? t('peer.btn_copied') : t('peer.btn_copy') }}</span>
        </button>
        <button class="btn btn-secondary" @click="downloadConf">
          <Icon name="download" :size="16" />
          <span>{{ t('peer.btn_download') }}</span>
        </button>
        <button class="btn btn-primary" @click="closeModal">{{ t('peer.btn_done') }}</button>
      </div>
    </div>
  </div>
`;
