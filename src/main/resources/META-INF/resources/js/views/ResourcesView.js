import { defineComponent } from "vue";
import { Icon } from "/js/Icons.js";
import { t, locale } from "/js/i18n.js";
import { onEscape, onSlashFocus } from "/js/keyboard.js";
import { confirmDialog } from "/js/confirmDialog.js";

// Resources of a single site. The site is passed via route param :siteId.
// Each resource has a list of ports (port + transport + protocol-label).
// Ports are managed inline (add/remove inside the row), not via a separate modal.
export default defineComponent({
  name: "ResourcesView",
  components: { Icon },
  props: {
    siteId: { type: String, required: true },
    ironRdpEnabled: { type: Boolean, default: false },
  },
  data() {
    return {
      lang: locale.current,
      site: null,
      resources: [],
      loading: true,
      error: null,
      // Card grid vs. compact list with multi-select + bulk delete
      viewMode: "cards",     // 'cards' | 'list'
      quickFilter: "",       // matches against name or ip, substring, case-insensitive
      selectedIds: [],
      bulkDeleting: false,
      sortKey: "name",
      sortDir: 1,        // -1 = desc, 1 = asc
      // Create/edit resource modal
      modal: null,
      form: { name: "", ip: "", description: "", type: "computer", dnsName: "" },
      editId: null,
      submitting: false,
      formError: null,
      identifying: false,
      identifyResult: null, // { hostname, mac, vendor } | null, cleared on modal close/open
      // Inline port form (one per resource at a time). The same form both
      // adds and edits: portEditId null means add, a port id means edit
      // (issue #82 — editing used to be delete-and-recreate, which silently
      // revoked every port-scoped grant on the port).
      portFormFor: null,
      portEditId: null,
      copiedUrl: null,
      portForm: { allPorts: false, port: "", portEnd: "", transport: "tcp", protocol: "", label: "", pathPrefix: "", defaultUser: "", alsoSftp: false, links: [],
        // #72: empty string, not 0 — the port is "unlimited" until the admin
        // types a number, and 0 would mean "nobody may ever reach it".
        maxConcurrentUsers: "", maxReservationMinutes: "", autoApproveReservations: true,
        // RDP flags travel with the form so an edit cannot silently clear
        // them: PortRequest has primitive booleans, so an omitted key is
        // read as false on the server.
        rdpClipboard: false, rdpFileTransfer: false, rdpAccessMode: "native" },
      portError: null,
      // Port-group apply (separate inline form, one resource at a time)
      portGroups: [],
      groupFormFor: null,
      selectedGroupId: "",
      groupError: null,
      groupApplyInfo: null,  // small feedback line after a successful apply
      // Port-range scan (port-scan-range): one resource's own IP, admin-typed
      // range, TCP-only. Separate state from the device-discovery scan above —
      // different job registry on the server, different target shape (one IP,
      // not a CIDR), and the two can run for different resources at once.
      portScanFor: null,        // resource id the panel is open for
      portScanSpec: "",         // admin input; empty = server default (PortRange.DEFAULT_SPEC)
      portScanState: null,      // null | 'running' | 'done' | 'cancelled' | 'error'
      portScanJobId: null,
      portScanProgress: { done: 0, total: 0 },
      portScanPorts: [],        // [{ port, service, added }], appended as found
      portScanError: null,
      portScanPollTimer: null,
      // Device discovery (ADR-0014)
      scanOpen: false,
      scanState: null,       // 'consent' | 'running' | 'done' | 'error'
      scanJobId: null,
      scanHosts: [],         // enriched with _selected / _name / _type for the review table
      scanProgress: { done: 0, total: 0 },
      scanFound: 0,          // live count of hosts found so far
      // Which name/MAC sources this network's scan can use (issue #79) —
      // constant for the whole scan, so it rides along on the start response.
      scanSources: [],
      // Issue #74: a network with no DNS server has no reverse-DNS source at
      // all — the hub's own resolver knows nothing about a network reached
      // through a gateway — so the scan falls back to self-reported names and
      // everything else imports as "computer-<octet>". Fixable here rather
      // than three screens away.
      scanDnsInput: "",
      scanDnsSaving: false,
      scanDnsError: null,
      // Only true when the DNS server was set from inside this dialog — the
      // re-scan offer is for the admin who just changed the outcome, not a
      // banner on every scan of a properly configured network.
      scanDnsJustSaved: false,
      // Hosts as they arrive mid-sweep (issue #75) — read-only, kept apart from
      // scanHosts so the review table's per-row edits are never built from a
      // list that is still growing underneath them.
      scanLiveHosts: [],
      adoptPorts: true,      // adopt each host's discovered open ports on import
      scanError: null,
      scanCanForce: false,
      scanPollTimer: null,
      importing: false,
    };
  },
  async mounted() {
    await Promise.all([this.loadSite(), this.loadResources(), this.loadPortGroups()]);
    this.focusFromQuery();
    this._offEscape = onEscape(() => {
      if (this.scanOpen) this.closeScan();
      else if (this.portScanFor) this.closePortScan();
      else if (this.modal) this.closeModal();
    });
    this._offSlash = onSlashFocus(() => this.$refs.searchInput);
  },
  unmounted() {
    // Navigating away mid-scan must not leave a poll loop running or a scan
    // orphaned on the hub — closeScan clears the timer and cancels the job.
    if (this.scanOpen) this.closeScan();
    if (this.portScanFor) this.closePortScan();
    if (this._offEscape) this._offEscape();
    if (this._offSlash) this._offSlash();
  },
  watch: {
    siteId: {
      async handler() {
        await Promise.all([this.loadSite(), this.loadResources()]);
      },
    },
    // Pre-fill the default port when a protocol is picked. Keep a hand-typed
    // custom port: only overwrite when the field is empty or still holds the
    // previous protocol's default. The user can always change it afterwards.
    "portForm.protocol"(newProto, oldProto) {
      const defaults = {
        RDP: 3389, VNC: 5900, SSH: 22, SFTP: 22, HTTP: 80, HTTPS: 443, SMB: 445, PRINT: 631, X11: 6000,
        POSTGRES: 5432, MYSQL: 3306, MARIADB: 3306, KAFKA: 9092, NATS: 4222, EMS: 7222, HOMEASSISTANT: 8123, IOBROKER: 8081,
      };
      const next = defaults[newProto];
      if (next === undefined) return; // CUSTOM / "—": leave the port as-is
      const cur = String(this.portForm.port ?? "");
      if (cur === "" || cur === String(defaults[oldProto] ?? "")) {
        this.portForm.port = next;
      }
    },
  },
  computed: {
    _lang() { return locale.current; },
    // CIDR range size is known up front, so total is stable from the first
    // poll — no indeterminate phase needed before showing real progress.
    scanProgressPct() {
      const { done, total } = this.scanProgress;
      if (!total) return 0;
      return Math.min(100, Math.round((done / total) * 100));
    },
    // Issue #79: the scan asks several name/MAC sources per host and any of them
    // may legitimately answer nothing. Naming the ones that will not even be
    // tried, and why, is what separates "this device stayed quiet" from "we
    // never asked" — otherwise a half-empty Name column reads as a broken scan.
    scanActiveSources() {
      void this._lang;
      return this.scanSources.filter((s) => s.active).map((s) => t("discovery.src_" + s.id));
    },
    // Grouped by reason rather than listed per source: on a remote network three
    // sources drop out for the one same reason, and repeating it three times
    // would bury it.
    scanInactiveSources() {
      void this._lang;
      const groups = new Map();
      for (const s of this.scanSources) {
        if (s.active) continue;
        const reason = s.reason || "unavailable";
        if (!groups.has(reason)) groups.set(reason, []);
        groups.get(reason).push(t("discovery.src_" + s.id));
      }
      return [...groups.entries()].map(([reason, names]) => ({
        reason,
        names: names.join(" · "),
        why: t("discovery.src_why_" + reason),
      }));
    },
    // True while this network cannot resolve registered names at all. The
    // scan-source line (#79) already says so once a scan is running; this is
    // what lets the admin do something about it, before and after (#74).
    siteHasNoDnsServer() {
      return !!this.site && !this.site.dnsServerIp;
    },
    // Suggestion, never a silent pre-fill — same rule as the network form's
    // own DNS field and the resource DNS name below. Most branch routers
    // answer on the first host of the network, but that is a guess.
    scanDnsSuggestion() {
      if (this.scanDnsInput) return "";
      const octets = ((this.site && this.site.cidr) || "").split("/")[0].trim().split(".");
      if (octets.length !== 4 || octets.some((o) => o === "" || isNaN(Number(o)))) return "";
      return `${octets[0]}.${octets[1]}.${octets[2]}.1`;
    },
    // Never written into form.dnsName automatically — shown as a placeholder/
    // accept-chip only, so doing nothing before Save leaves the field exactly
    // as empty as it was, instead of silently keeping a value nobody chose.
    dnsNameSuggestion() {
      return this.form.dnsName ? "" : this.slugifyDnsName(this.form.name);
    },
    identifiedVendor() {
      return this.identifyResult ? this.identifyResult.vendor : null;
    },
    filteredResources() {
      const q = this.quickFilter.trim().toLowerCase();
      if (!q) return this.resources;
      return this.resources.filter((r) =>
        (r.name || "").toLowerCase().includes(q) || (r.ip || "").toLowerCase().includes(q));
    },
    sortedResources() {
      const k = this.sortKey;
      const d = this.sortDir;
      const list = [...this.filteredResources];
      list.sort((a, b) => {
        if (k === "type") {
          const av = this.typeLabel(a.type || "computer");
          const bv = this.typeLabel(b.type || "computer");
          return d * av.localeCompare(bv);
        }
        const av = a[k] || "";
        const bv = b[k] || "";
        return d * av.localeCompare(bv, undefined, { numeric: true });
      });
      return list;
    },
    typeLabels() {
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
  },
  methods: {
    t(key, vars) { return t(key, vars); },
    async loadSite() {
      try {
        const res = await fetch("/api/v1/sites/" + this.siteId);
        if (res.ok) this.site = await res.json();
      } catch {}
    },
    async loadPortGroups() {
      try {
        const res = await fetch("/api/v1/port-groups");
        if (res.ok) this.portGroups = await res.json();
      } catch {}
    },
    openGroupForm(resourceId) {
      this.groupFormFor = resourceId;
      this.selectedGroupId = this.portGroups.length > 0 ? this.portGroups[0].id : "";
      this.groupError = null;
      this.groupApplyInfo = null;
      // Close the manual port form if open so the two UIs don't stack.
      this.portFormFor = null;
    },
    closeGroupForm() {
      this.groupFormFor = null;
      this.groupError = null;
      this.groupApplyInfo = null;
    },
    selectedGroupMembers() {
      const g = this.portGroups.find((x) => x.id === this.selectedGroupId);
      return g ? g.members : [];
    },
    async applyGroup() {
      if (!this.groupFormFor || !this.selectedGroupId) return;
      this.groupError = null;
      this.groupApplyInfo = null;
      try {
        const res = await fetch("/api/v1/resources/" + this.groupFormFor + "/ports/apply-group", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ portGroupId: this.selectedGroupId }),
        });
        if (!res.ok) {
          const body = await res.text();
          throw new Error("HTTP " + res.status + (body ? " — " + body.slice(0, 200) : ""));
        }
        const result = await res.json();
        await this.loadResources();
        if (result.added === 0 && result.skippedExisting > 0) {
          this.groupApplyInfo = t("resources.group_all_present");
        } else {
          this.groupApplyInfo = t("resources.group_added", { n: result.added })
              + (result.skippedExisting > 0
                  ? t("resources.group_skipped", { n: result.skippedExisting })
                  : ".");
        }
      } catch (e) {
        this.groupError = t("resources.error_save", { error: e.message });
      }
    },
    async loadResources() {
      this.loading = true;
      this.error = null;
      try {
        const res = await fetch("/api/v1/sites/" + this.siteId + "/resources");
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.resources = await res.json();
      } catch (e) {
        this.error = t("resources.error_load", { error: e.message });
      } finally {
        this.loading = false;
      }
    },
    // The all-resources overview links here with ?resource=<id>: narrow the
    // list to that resource and leave it at that — the card is what you came
    // for (ports, grants), the edit dialog is one click away if you want it.
    // A deleted id is not an error — the list just stays as it is. The param
    // is dropped afterwards so a reload does not filter again.
    focusFromQuery() {
      const id = this.$route.query.resource;
      if (!id) return;
      const r = this.resources.find((x) => x.id === id);
      if (r) this.quickFilter = r.name;
      const { resource, ...rest } = this.$route.query;
      this.$router.replace({ query: rest });
    },
    openCreate() {
      this.modal = "create";
      this.editId = null;
      this.form = { name: "", ip: "", description: "", type: "computer", dnsName: "", dnsFlat: false, dnsWildcard: false, dnsAliasesText: "", ip6: "", mac: "", linkFqdn: "" };
      this.formError = null;
      this.identifyResult = null;
    },
    // The alias field is one comma/space separated text input; the API takes a list.
    formPayload() {
      const { dnsAliasesText, ...rest } = this.form;
      const dnsAliases = (dnsAliasesText || "").split(/[\s,;]+/).filter(Boolean);
      return { ...rest, dnsAliases };
    },
    openEdit(r) {
      this.modal = "edit";
      this.editId = r.id;
      // dnsName stays exactly what's on the resource — empty stays empty.
      // dnsNameSuggestion (computed) offers a suggestion without writing it
      // in; accepting it is one explicit click (acceptDnsNameSuggestion).
      this.form = {
        name: r.name, ip: r.ip, description: r.description || "", type: r.type || "computer",
        dnsName: r.dnsName || "", dnsFlat: !!r.dnsFlat, dnsWildcard: !!r.dnsWildcard, mac: r.mac || "",
        dnsAliasesText: (r.dnsAliases || []).join(", "), ip6: r.ip6 || "", linkFqdn: r.linkFqdn || "",
      };
      this.formError = null;
      this.identifyResult = null;
    },
    acceptDnsNameSuggestion() {
      this.form.dnsName = this.dnsNameSuggestion;
    },
    // On-demand re-identification (issue #76) for an already-registered
    // resource — only meaningful once it exists (create-mode has no id to
    // target yet, so the button is disabled there, see the template).
    async identifyResource() {
      if (!this.editId) return;
      this.identifying = true;
      this.identifyResult = null;
      try {
        const res = await fetch("/api/v1/resources/" + this.editId + "/identify", { method: "POST" });
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.identifyResult = await res.json();
        // MAC is low-risk, pre-fill it directly — the admin can still edit
        // or clear it before Save, same as any other typed field. Hostname
        // stays a suggestion only (see acceptIdentifiedName) since a
        // resource's existing name may be deliberately curated.
        if (this.identifyResult.mac) this.form.mac = this.identifyResult.mac;
      } catch (e) {
        this.formError = t("resources.error_identify", { error: e.message });
      } finally {
        this.identifying = false;
      }
    },
    acceptIdentifiedName() {
      if (this.identifyResult && this.identifyResult.hostname) {
        this.form.name = this.identifyResult.hostname;
      }
    },
    // Mirrors the backend's DNS-label rule (Resource.dnsName / ResourceDto):
    // lowercase, non [a-z0-9] runs collapsed to a hyphen, no leading/trailing
    // hyphen, max 63 chars. A pure suggestion — the admin can still type
    // anything else (server-side validation is the actual source of truth).
    slugifyDnsName(name) {
      const slug = (name || "").trim().toLowerCase()
        .replace(/[^a-z0-9]+/g, "-")
        .replace(/^-+|-+$/g, "");
      return slug.slice(0, 63).replace(/-+$/g, "");
    },
    closeModal() {
      this.modal = null;
      this.editId = null;
      this.formError = null;
      this.identifyResult = null;
    },
    async submit() {
      this.submitting = true;
      this.formError = null;
      try {
        const url = this.editId
            ? "/api/v1/resources/" + this.editId
            : "/api/v1/sites/" + this.siteId + "/resources";
        const method = this.editId ? "PUT" : "POST";
        const res = await fetch(url, {
          method,
          headers: { "content-type": "application/json" },
          body: JSON.stringify(this.formPayload()),
        });
        if (!res.ok) {
          const body = await res.text();
          throw new Error("HTTP " + res.status + (body ? " — " + body.slice(0, 200) : ""));
        }
        await this.loadResources();
        this.closeModal();
      } catch (e) {
        this.formError = t("resources.error_save", { error: e.message });
      } finally {
        this.submitting = false;
      }
    },
    /** Delete from inside the edit dialog — same confirm, same call, and the
     *  dialog closes only once it actually succeeded, so a failure leaves the
     *  form open with the error rather than dropping the user back onto a list
     *  where nothing changed. */
    async deleteFromEdit() {
      const id = this.editId;
      if (!id) return;
      const deleted = await this.deleteResource({ id, name: this.form.name });
      if (deleted) this.closeModal();
    },
    async deleteResource(r) {
      if (!await confirmDialog(t("resources.confirm_delete", { name: r.name }))) return false;
      try {
        const res = await fetch("/api/v1/resources/" + r.id, { method: "DELETE" });
        if (!res.ok) throw new Error("HTTP " + res.status);
        await this.loadResources();
        return true;
      } catch (e) {
        this.error = t("resources.error_delete", { error: e.message });
        return false;
      }
    },
    setView(mode) {
      this.viewMode = mode;
      if (mode === "cards") this.selectedIds = [];
    },
    isSelected(id) {
      return this.selectedIds.includes(id);
    },
    toggleSelect(id) {
      this.selectedIds = this.isSelected(id)
        ? this.selectedIds.filter((x) => x !== id)
        : [...this.selectedIds, id];
    },
    allSelected() {
      return this.resources.length > 0 && this.selectedIds.length === this.resources.length;
    },
    toggleSelectAll() {
      this.selectedIds = this.allSelected() ? [] : this.resources.map((r) => r.id);
    },
    async bulkDelete() {
      const n = this.selectedIds.length;
      if (n === 0) return;
      if (!await confirmDialog(t("resources.confirm_bulk_delete", { n }))) return;
      this.bulkDeleting = true;
      try {
        const res = await fetch("/api/v1/resources/bulk-delete", {
          method: "POST", headers: { "content-type": "application/json" },
          body: JSON.stringify({ ids: this.selectedIds }),
        });
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.selectedIds = [];
        await this.loadResources();
      } catch (e) {
        this.error = t("resources.error_delete", { error: e.message });
      } finally {
        this.bulkDeleting = false;
      }
    },
    // resource-links-by-name: the names a port may link by — only the
    // resource's own (main name and aliases), never free text.
    // resource-urls-visible: the finished URLs of a web port, as the portal builds them from
    // what is stored. A partner's public name stands in for the IP; a DNS label is shown as it
    // is stored (the hub's resolver adds the zone).
    portUrls(r, p) {
      if (p.protocol !== "HTTP" && p.protocol !== "HTTPS") return [];
      // "all ports" (0) and ranges have no single address to open.
      if (!p.port || p.portEnd) return [];
      const scheme = p.protocol === "HTTPS" ? "https" : "http";
      const host = (h) => {
        if (h === "ip") return r.ip;
        if (h === "@fqdn") return r.linkFqdn || r.ip;
        return h || (r.linkFqdn || r.dnsName || r.ip);
      };
      const url = (h, path) => scheme + "://" + host(h) + ":" + p.port + (path || "");
      const out = [{ label: p.label || "", url: url(p.linkHost, p.pathPrefix) }];
      for (const l of p.links || []) out.push({ label: l.label, url: url(l.host || p.linkHost, l.path) });
      return out;
    },
    async copyUrl(url) {
      try {
        if (navigator.clipboard && window.isSecureContext) await navigator.clipboard.writeText(url);
        else {
          const ta = document.createElement("textarea");
          ta.value = url; ta.style.position = "fixed"; ta.style.opacity = "0";
          document.body.appendChild(ta); ta.select(); document.execCommand("copy"); document.body.removeChild(ta);
        }
        this.copiedUrl = url;
        setTimeout(() => { if (this.copiedUrl === url) this.copiedUrl = null; }, 2000);
      } catch { /* the URL stays selectable in the list */ }
    },
    addPortLink() { this.portForm.links.push({ label: "", host: "", sub: "", path: "" }); },
    // link-host-wildcard: with a wildcard on the resource, a link may point at "<label>.<name>".
    // The form keeps the choice "@sub" plus the label; the server stores "<label>.<name>".
    portLinkWildcardBase() {
      const r = this.resources.find((x) => x.id === this.portFormFor);
      return r && r.dnsWildcard && r.dnsName ? r.dnsName : "";
    },
    splitLinkHost(host) {
      const h = host || "";
      const dot = h.indexOf(".");
      return dot > 0 && h[0] !== "@" ? { host: "@sub", sub: h.slice(0, dot), subBase: h.slice(dot + 1) } : { host: h, sub: "", subBase: "" };
    },
    joinLinkHost(host, sub, subBase) {
      if (host !== "@sub") return host || null;
      const label = (sub || "").trim().toLowerCase();
      return label ? label + "." + (subBase || this.portLinkWildcardBase()) : null;
    },
    removePortLink(i) { this.portForm.links.splice(i, 1); },
    portLinkNames() {
      const r = this.resources.find((x) => x.id === this.portFormFor);
      if (!r || !r.dnsName) return [];
      return [r.dnsName, ...(r.dnsAliases || [])];
    },
    // The partner's own public name (external networks), a choice of its own
    // in the port's link-host select.
    portLinkFqdn() {
      const r = this.resources.find((x) => x.id === this.portFormFor);
      return r && r.linkFqdn ? r.linkFqdn : "";
    },
    isExternalSite() { return !!this.site && this.site.kind === "external"; },
    // An "all ports" entry opens every port, so a web-only RDP port on the same
    // resource stops being a protection: say so while it is being set up, either way round.
    allPortsWarning() {
      const r = this.resources.find((x) => x.id === this.portFormFor);
      const others = ((r && r.ports) || []).filter((p) => p.id !== this.portEditId);
      if (this.portForm.allPorts && others.some((p) => p.rdpAccessMode === "web-only")) {
        return t("resources.warn_all_ports_web_only");
      }
      if (!this.portForm.allPorts && this.portForm.rdpAccessMode === "web-only" && others.some((p) => p.port === 0)) {
        return t("resources.warn_web_only_all_ports");
      }
      return null;
    },
    openPortForm(resourceId) {
      this.portFormFor = resourceId;
      this.portEditId = null;
      this.portForm = { allPorts: false, port: "", portEnd: "", transport: "tcp", protocol: "", label: "", pathPrefix: "", defaultUser: "", alsoSftp: false, links: [], linkHost: "", linkSub: "", linkSubBase: "",
        maxConcurrentUsers: "", maxReservationMinutes: "", autoApproveReservations: true,
        rdpClipboard: false, rdpFileTransfer: false, rdpAccessMode: "native" };
      this.portError = null;
      // Close the group-apply UI to keep only one inline form open at a time.
      this.groupFormFor = null;
    },
    // Opens the same inline form pre-filled from an existing port (#82).
    // Every field the server stores is carried over, including the ones the
    // form does not render for the current protocol — a round-trip must not
    // drop what it cannot show.
    openPortEdit(resourceId, p) {
      this.portFormFor = resourceId;
      this.portEditId = p.id;
      this.portForm = {
        allPorts: p.port === 0,
        port: p.port === 0 ? "" : String(p.port),
        portEnd: p.portEnd == null ? "" : String(p.portEnd),
        transport: p.transport,
        protocol: p.protocol,
        label: p.label || "",
        pathPrefix: p.pathPrefix || "",
        defaultUser: p.defaultUser || "",
        alsoSftp: !!p.alsoSftp,
        links: (p.links || []).map((l) => ({ label: l.label, ...this.splitLinkHost(l.host), path: l.path || "" })),
        ...(() => { const s = this.splitLinkHost(p.linkHost); return { linkHost: s.host, linkSub: s.sub, linkSubBase: s.subBase }; })(),
        maxConcurrentUsers: p.maxConcurrentUsers == null ? "" : String(p.maxConcurrentUsers),
        maxReservationMinutes: p.maxReservationMinutes == null ? "" : String(p.maxReservationMinutes),
        autoApproveReservations: p.autoApproveReservations !== false,
        rdpClipboard: !!p.rdpClipboard,
        rdpFileTransfer: !!p.rdpFileTransfer,
        rdpAccessMode: p.rdpAccessMode || "native",
      };
      this.portError = null;
      this.groupFormFor = null;
    },
    closePortForm() {
      this.portFormFor = null;
      this.portEditId = null;
      this.portError = null;
    },
    // -- Port-range scan (port-scan-range) -----------------------------------
    // One resource's own IP, admin-typed range, TCP-only — the counterpart to
    // the device-discovery scan above, which enumerates a whole CIDR at 15
    // fixed ports to decide what is alive. This one already knows the target
    // and asks what it offers.
    openPortScan(resourceId) {
      // A scan running for a different resource has a poll loop still
      // ticking (setTimeout, reading this.portScanFor/portScanJobId
      // reactively) — switching those out from under it without first
      // tearing it down the same way closePortScan() would sends the next
      // tick's request at the new resource with the old (or a blanked)
      // job id, which 404s and orphans the still-running scan server-side.
      if (this.portScanFor && this.portScanFor !== resourceId) {
        this.closePortScan();
      }
      this.portScanFor = resourceId;
      this.portScanSpec = "";
      this.portScanState = null;
      this.portScanJobId = null;
      this.portScanProgress = { done: 0, total: 0 };
      this.portScanPorts = [];
      this.portScanError = null;
      // Only one inline panel open at a time.
      this.closePortForm();
      this.groupFormFor = null;
    },
    closePortScan() {
      if (this.portScanPollTimer) { clearTimeout(this.portScanPollTimer); this.portScanPollTimer = null; }
      // Best-effort cancel a scan still running on the hub.
      if (this.portScanJobId && this.portScanState === "running") {
        fetch("/api/v1/resources/" + this.portScanFor + "/port-scan/" + this.portScanJobId, { method: "DELETE" }).catch(() => {});
      }
      this.portScanFor = null;
      this.portScanState = null;
      this.portScanJobId = null;
    },
    async startPortScan() {
      this.portScanState = "running";
      this.portScanError = null;
      this.portScanPorts = [];
      this.portScanProgress = { done: 0, total: 0 };
      try {
        const res = await fetch("/api/v1/resources/" + this.portScanFor + "/port-scan", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ ports: this.portScanSpec.trim() || null }),
        });
        if (!res.ok) {
          const body = await res.text();
          // 409 here is always a malformed range — the one thing an admin
          // typed that this endpoint can reject, shown as it came.
          throw new Error(body || "HTTP " + res.status);
        }
        const started = await res.json();
        this.portScanJobId = started.jobId;
        this.pollPortScan();
      } catch (e) {
        this.portScanState = "error";
        this.portScanError = t("resources.port_scan_error", { error: e.message });
      }
    },
    /** Stops the sweep but keeps the panel and what it already found (same
     *  reasoning as the discovery scan's abortScan) — an admin who has seen
     *  enough should not have to scan again to act on it. */
    async cancelPortScan() {
      if (this.portScanPollTimer) { clearTimeout(this.portScanPollTimer); this.portScanPollTimer = null; }
      try {
        await fetch("/api/v1/resources/" + this.portScanFor + "/port-scan/" + this.portScanJobId, { method: "DELETE" });
      } catch (e) {
        // The job is the hub's to stop; if the call failed we still show what we have.
      }
      await this.pollPortScan();
    },
    async pollPortScan() {
      try {
        const res = await fetch("/api/v1/resources/" + this.portScanFor + "/port-scan/" + this.portScanJobId);
        if (!res.ok) throw new Error("HTTP " + res.status);
        const s = await res.json();
        this.portScanProgress = { done: s.done, total: s.total };
        const state = s.state.toLowerCase();
        // Merge rather than replace: an already-added port must not lose its
        // _added flag just because the panel re-rendered from a fresh poll.
        // Also check the resource's own port list — a port that existed
        // before this scan even started (by hand, or from a port group) must
        // still be marked so its "Übernehmen" button doesn't offer to add it
        // again (that would just fail with a 409 the panel never showed, see
        // the fix to the error banner's visibility below) — but it was never
        // *added by the scan*, so it gets its own flag and its own label
        // ("Bekannt", not "✓ Übernommen") rather than falsely claiming credit.
        // Keyed on port+transport, same as the backend's own conflict check
        // (portConflictExists) — the scan and addScannedPort both only ever
        // deal in single tcp ports, so that's what this checks against.
        const resource = this.resources.find((r) => r.id === this.portScanFor);
        const existingTcpPorts = new Set(
          (resource?.ports || []).filter((rp) => rp.transport === "tcp" && rp.portEnd == null).map((rp) => rp.port));
        const addedByPort = new Map(this.portScanPorts.map((p) => [p.port, p._added]));
        this.portScanPorts = (s.openPorts || []).map((p) => ({
          ...p,
          _added: addedByPort.get(p.port) || false,
          _alreadyKnown: existingTcpPorts.has(p.port),
        }));
        if (state === "running") {
          this.portScanPollTimer = setTimeout(() => this.pollPortScan(), 400);
          return;
        }
        this.portScanState = state; // 'done' | 'cancelled' | 'failed'
        if (state === "failed") this.portScanError = t("resources.port_scan_error", { error: s.error || "?" });
      } catch (e) {
        this.portScanState = "error";
        this.portScanError = t("resources.port_scan_error", { error: e.message });
      }
    },
    /** Guesses a protocol label from the scanned service name — best-effort,
     *  same spirit as the backend's own fallback for a discovery import,
     *  editable afterwards like any other port. Only a fallback: the backend
     *  now actively probes each open port (port-protocol-detect) and reports
     *  a real answer in `p.protocol` whenever it found one, which is always
     *  preferred over this name-based guess. */
    portScanProtocolGuess(service) {
      const known = ["SSH", "HTTP", "HTTPS", "SMB", "RDP", "VNC"];
      return known.includes(service) ? service : "CUSTOM";
    },
    /** One line for the scanned-port chip's tooltip: what was actually seen,
     *  not just guessed from the port number. */
    portScanDetail(p) {
      const parts = [];
      if (p.title) parts.push(p.title);
      if (p.certCn) parts.push("Cert CN: " + p.certCn);
      if (p.nlaRequired === true) parts.push("NLA/CredSSP required");
      if (p.nlaRequired === false) parts.push(t("resources.port_scan_no_nla"));
      return parts.join(" · ") || null;
    },
    /** Adds one scanned port as a real ResourcePort — the same endpoint the
     *  manual "Add port" form posts to, so nothing here re-implements the
     *  validation or the audit trail that already lives there. */
    async addScannedPort(p) {
      try {
        const res = await fetch("/api/v1/resources/" + this.portScanFor + "/ports", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({
            port: p.port, portEnd: null, transport: "tcp",
            protocol: p.protocol || this.portScanProtocolGuess(p.service),
            label: p.title || p.service || null, pathPrefix: null,
            maxConcurrentUsers: null, maxReservationMinutes: null, autoApproveReservations: true,
            rdpClipboard: false, rdpFileTransfer: false, rdpAccessMode: "native",
          }),
        });
        if (!res.ok) { this.portScanError = await res.text(); return; }
        p._added = true;
        await this.loadResources();
      } catch (e) {
        this.portScanError = t("resources.port_scan_error", { error: e.message });
      }
    },
    // One-line summary of what a port is configured as, for the chip title —
    // the chip itself only has room for the two or three that change what the
    // port *is*.
    portTooltip(p) {
      const parts = [];
      if (p.label) parts.push(p.label);
      if (p.pathPrefix) parts.push(t("resources.label_path_prefix") + ": " + p.pathPrefix);
      if (p.maxConcurrentUsers != null) {
        parts.push(t("resources.field_capacity") + ": " + p.maxConcurrentUsers);
        if (p.maxReservationMinutes != null) {
          parts.push(t("resources.field_max_reservation") + ": " + p.maxReservationMinutes + " min");
        }
        parts.push(p.autoApproveReservations === false
          ? t("resources.port_tip_approval") : t("resources.port_tip_auto_approve"));
      }
      if (p.protocol === "RDP") {
        const redirects = [];
        if (p.rdpClipboard) redirects.push(t("resources.field_rdp_clipboard"));
        if (p.rdpFileTransfer) redirects.push(t("resources.field_rdp_file_transfer"));
        if (redirects.length) {
          parts.push(t("resources.rdp_redirects_title") + ": " + redirects.join(", "));
        }
        if (p.rdpAccessMode === "web-only") parts.push(t("resources.rdp_mode_web_only"));
      }
      return parts.join(" · ");
    },
    async submitPort() {
      this.portError = null;
      try {
        let portNum, portEnd;
        if (this.portForm.allPorts) {
          portNum = 0;
          portEnd = null;
        } else {
          portNum = parseInt(this.portForm.port, 10);
          if (isNaN(portNum) || portNum < 1 || portNum > 65535) {
            this.portError = t("resources.port_range_invalid");
            return;
          }
          portEnd = this.portForm.portEnd ? parseInt(this.portForm.portEnd, 10) : null;
          if (portEnd !== null && (isNaN(portEnd) || portEnd <= portNum || portEnd > 65535)) {
            this.portError = t("resources.port_end_invalid");
            return;
          }
        }
        const base = "/api/v1/resources/" + this.portFormFor + "/ports";
        const res = await fetch(this.portEditId ? base + "/" + this.portEditId : base, {
          method: this.portEditId ? "PUT" : "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({
            port: portNum,
            portEnd,
            transport: this.portForm.transport,
            protocol: this.portForm.protocol,
            label: this.portForm.label || null,
            pathPrefix: this.portForm.pathPrefix || null,
            defaultUser: this.portForm.defaultUser || null,
            alsoSftp: this.portForm.protocol === "SSH" && this.portForm.alsoSftp,
            // port-multi-links: always sent for a web port, so removing the last link sticks
            links: this.portForm.protocol === "HTTP" || this.portForm.protocol === "HTTPS"
              ? this.portForm.links.filter((l) => l.label.trim()).map((l) => ({ label: l.label.trim(), host: this.joinLinkHost(l.host, l.sub, l.subBase), path: l.path.trim() || null }))
              : null,
            linkHost: this.joinLinkHost(this.portForm.linkHost, this.portForm.linkSub, this.portForm.linkSubBase),
            // Blank capacity fields go over the wire as null ("unlimited" /
            // "no ceiling"), not as 0 or "" — the server distinguishes absent
            // from zero and the entity treats null as "not reservable".
            maxConcurrentUsers: this.portForm.maxConcurrentUsers === "" || this.portForm.maxConcurrentUsers == null
                ? null : Number(this.portForm.maxConcurrentUsers),
            maxReservationMinutes: this.portForm.maxReservationMinutes === "" || this.portForm.maxReservationMinutes == null
                ? null : Number(this.portForm.maxReservationMinutes),
            autoApproveReservations: this.portForm.autoApproveReservations,
            rdpClipboard: this.portForm.rdpClipboard,
            rdpFileTransfer: this.portForm.rdpFileTransfer,
            rdpAccessMode: this.portForm.rdpAccessMode,
          }),
        });
        if (!res.ok) {
          // 409 names the colliding port and is the one message the admin can
          // act on, so it is shown as it came rather than wrapped in an
          // HTTP-status line.
          const body = await res.text();
          if (res.status === 409) { this.portError = body || t("resources.port_conflict"); return; }
          throw new Error("HTTP " + res.status + (body ? " — " + body.slice(0, 200) : ""));
        }
        await this.loadResources();
        this.closePortForm();
      } catch (e) {
        this.portError = t("resources.error_port_save", { error: e.message });
      }
    },
    async deletePort(resourceId, port) {
      if (!await confirmDialog(t("resources.confirm_port"))) return;
      try {
        const res = await fetch("/api/v1/resources/" + resourceId + "/ports/" + port.id, { method: "DELETE" });
        if (!res.ok) throw new Error("HTTP " + res.status);
        await this.loadResources();
      } catch (e) {
        this.error = t("resources.error_port_del", { error: e.message });
      }
    },
    backToSites() {
      this.$router.push({ name: "sites" });
    },
    typeLabel(type) {
      return this.typeLabels[type] || type;
    },
    sortBy(key) {
      if (this.sortKey === key) this.sortDir *= -1;
      else { this.sortKey = key; this.sortDir = 1; }
    },
    sortIcon(key) {
      if (this.sortKey !== key) return "↕";
      return this.sortDir === 1 ? "↑" : "↓";
    },

    // -- Device discovery (ADR-0014) --------------------------------------
    // Saves the DNS server on the network from inside the scan dialog, so the
    // admin fixes it where they notice it rather than navigating to the
    // network's settings and back (#74). Sends the site's existing fields
    // unchanged — this is a PUT, and a partial body would clear them.
    async saveScanDnsServer() {
      const ip = this.scanDnsInput.trim();
      if (!ip || !this.site) return;
      this.scanDnsSaving = true;
      this.scanDnsError = null;
      try {
        const res = await fetch("/api/v1/sites/" + this.site.id, {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({
            name: this.site.name,
            cidr: this.site.cidr,
            description: this.site.description,
            gatewayPeerId: this.site.gatewayPeerId || null,
            subdomain: this.site.subdomain || null,
            dnsServerIp: ip,
          }),
        });
        if (!res.ok) throw new Error((await res.text()) || "HTTP " + res.status);
        this.site = await res.json();
        this.scanDnsInput = "";
        this.scanDnsJustSaved = true;
      } catch (e) {
        this.scanDnsError = t("discovery.dns_save_error", { error: e.message });
      } finally {
        this.scanDnsSaving = false;
      }
    },
    // Back to the consent step, so the scan can be re-run with the DNS server
    // now in place rather than the dialog having to be closed and reopened.
    rescanAfterDnsChange() {
      this.scanState = "consent";
      this.scanDnsJustSaved = false;
      this.scanHosts = [];
      this.scanLiveHosts = [];
      this.scanJobId = null;
      this.scanError = null;
      this.scanFound = 0;
      this.scanSources = [];
    },
    openScan() {
      this.scanOpen = true;
      this.scanState = "consent";
      this.scanDnsInput = "";
      this.scanDnsError = null;
      this.scanDnsJustSaved = false;
      this.scanHosts = [];
      this.scanJobId = null;
      this.scanError = null;
      this.scanCanForce = false;
      this.scanFound = 0;
      this.scanSources = [];
      this.scanLiveHosts = [];
    },
    closeScan() {
      if (this.scanPollTimer) { clearTimeout(this.scanPollTimer); this.scanPollTimer = null; }
      // Best-effort cancel a scan still running on the hub.
      if (this.scanJobId && this.scanState === "running") {
        fetch("/api/v1/sites/" + this.siteId + "/discovery/scan/" + this.scanJobId, { method: "DELETE" }).catch(() => {});
      }
      this.scanOpen = false;
      this.scanState = null;
      this.scanJobId = null;
    },
    async startScan(force) {
      this.scanState = "running";
      this.scanError = null;
      this.scanCanForce = false;
      this.scanProgress = { done: 0, total: 0 };
      try {
        const url = "/api/v1/sites/" + this.siteId + "/discovery/scan" + (force ? "?force=true" : "");
        const res = await fetch(url, { method: "POST", headers: { "content-type": "application/json" } });
        if (!res.ok) {
          const body = await res.text();
          // The gateway-handshake precondition is the one 409 an admin can deliberately
          // override — e.g. pre-configuring a site while enforcement is degraded (Docker
          // socket proxy not yet wired up), ahead of a native-instance rollout, where the
          // handshake timestamp is meaningless and they want to check reachability directly.
          // The same goes for a gateway at an edge hub, if the admin linked the hubs themselves.
          if (res.status === 409 && !force && (body.includes("not connected") || body.includes("edge hub"))) {
            this.scanCanForce = true;
          }
          throw new Error(body || "HTTP " + res.status);
        }
        const started = await res.json();
        if (!started.jobId) throw new Error("scan response contained no jobId");
        this.scanJobId = started.jobId;
        this.scanSources = Array.isArray(started.sources) ? started.sources : [];
        this.pollScan();
      } catch (e) {
        this.scanState = "error";
        this.scanError = t("discovery.scan_error", { error: e.message });
      }
    },
    /**
     * Stops the sweep but stays on the dialog, so what it already found remains
     * readable and importable (issue #75). Deliberately different from closeScan,
     * which also cancels but throws the view away: an admin who aborts because
     * they have seen enough should not have to scan again to act on it.
     */
    async abortScan() {
      if (this.scanPollTimer) { clearTimeout(this.scanPollTimer); this.scanPollTimer = null; }
      const jobId = this.scanJobId;
      try {
        await fetch("/api/v1/sites/" + this.siteId + "/discovery/scan/" + jobId, { method: "DELETE" });
      } catch (e) {
        // The job is the hub's to stop; if the call failed we still show what we have.
      }
      await this.pollScan();
    },
    async pollScan() {
      try {
        const res = await fetch("/api/v1/sites/" + this.siteId + "/discovery/scan/" + this.scanJobId);
        if (!res.ok) throw new Error("HTTP " + res.status);
        const s = await res.json();
        this.scanProgress = { done: s.done, total: s.total };
        this.scanFound = s.found || 0;
        if (s.state === "running") {
          this.scanLiveHosts = s.hosts || [];
          this.scanPollTimer = setTimeout(() => this.pollScan(), 400);
          return;
        }
        if (s.state === "done" || s.state === "cancelled") {
          this.scanHosts = s.hosts.map((h) => {
            const name = this.suggestName(h);
            return {
              ...h,
              _selected: !h.alreadyRegistered,
              _name: name,
              _dnsName: this.slugifyDnsName(name),
              _type: (h.typeGuess && h.typeGuess !== "unknown") ? h.typeGuess : "computer",
              _mac: h.mac || "",
            };
          });
          this.scanState = s.state;
        } else {
          this.scanState = "error";
          this.scanError = s.error || t("discovery.failed");
        }
      } catch (e) {
        this.scanState = "error";
        this.scanError = t("discovery.scan_error", { error: e.message });
      }
    },
    suggestName(h) {
      // Prefer the reverse-DNS name (first label) when the hub could resolve it.
      if (h.hostname) {
        const label = h.hostname.split(".")[0].trim();
        if (label) return label;
      }
      const last = h.ip.split(".").pop();
      const base = (h.typeGuess && h.typeGuess !== "unknown") ? h.typeGuess : "host";
      return base + "-" + last;
    },
    scanSelectedCount() {
      return this.scanHosts.filter((h) => h._selected && !h.alreadyRegistered).length;
    },
    scanNewCount() {
      return this.scanHosts.filter((h) => !h.alreadyRegistered).length;
    },
    scanKnownCount() {
      return this.scanHosts.filter((h) => h.alreadyRegistered).length;
    },
    async importScan() {
      const chosen = this.scanHosts.filter((h) => h._selected && !h.alreadyRegistered);
      if (chosen.length === 0) return;
      this.importing = true;
      this.scanError = null;
      try {
        const res = await fetch("/api/v1/sites/" + this.siteId + "/discovery/import", {
          method: "POST", headers: { "content-type": "application/json" },
          body: JSON.stringify({ hosts: chosen.map((h) => ({
            ip: h.ip, name: h._name, type: h._type, dnsName: h._dnsName || "",
            ports: this.adoptPorts ? (h.openPorts || []) : [],
            mac: h._mac || "",
          })) }),
        });
        if (!res.ok) throw new Error((await res.text()) || "HTTP " + res.status);
        await this.loadResources();
        this.closeScan();
      } catch (e) {
        this.scanError = t("discovery.import_error", { error: e.message });
      } finally {
        this.importing = false;
      }
    },
  },
  template: `
    <div class="page-header">
      <div style="display: flex; align-items: center; gap: var(--space-3)">
        <button class="btn btn-ghost btn-sm" @click="backToSites">← {{ t('resources.back_sites') }}</button>
        <div style="display: flex; flex-direction: column; gap: 2px">
          <h1 style="margin: 0; font-size: var(--text-xl); font-weight: 600; letter-spacing: -0.02em">{{ t('resources.title') }}</h1>
          <div v-if="site" style="display: flex; align-items: center; gap: var(--space-2); font-size: var(--text-xs); color: var(--fg3)">
            <span>{{ site.name }}</span>
            <span style="color: var(--border-strong)">·</span>
            <span class="mono" :title="(site.cidrs || []).join(', ')">{{ site.cidr }}<span v-if="site.cidrs && site.cidrs.length > 1"> +{{ site.cidrs.length - 1 }}</span></span>
            <span style="color: var(--border-strong)">·</span>
            <span>{{ resources.length }} Host{{ resources.length !== 1 ? 's' : '' }}</span>
          </div>
        </div>
      </div>
      <div style="display: flex; gap: var(--space-2)">
        <input ref="searchInput" class="input input-sm" type="search" v-model="quickFilter"
               :placeholder="t('resources.quickfilter_ph')" style="width: 180px" />
        <div style="display: inline-flex; border: 1px solid var(--border); border-radius: var(--radius-md); overflow: hidden">
          <button class="btn btn-sm" :class="viewMode === 'cards' ? 'btn-secondary' : 'btn-ghost'"
                  style="border: none; border-radius: 0" @click="setView('cards')">{{ t('resources.view_cards') }}</button>
          <button class="btn btn-sm" :class="viewMode === 'list' ? 'btn-secondary' : 'btn-ghost'"
                  style="border: none; border-radius: 0" @click="setView('list')">{{ t('resources.view_list') }}</button>
        </div>
        <button v-if="site" class="btn btn-secondary btn-sm" @click="openScan">
          <Icon name="networks" :size="13" />{{ t('discovery.scan_btn') }}
        </button>
        <button class="btn btn-primary btn-sm" @click="openCreate">{{ t('resources.create_btn') }}</button>
      </div>
    </div>

    <div v-if="error" class="error-banner">{{ error }}</div>
    <div v-if="loading" style="display: flex; flex-direction: column; gap: var(--space-3)">
      <div v-for="i in 4" :key="i" style="display: flex; gap: var(--space-4); align-items: center">
        <div class="skeleton" style="width: 24px; height: 24px; border-radius: var(--radius-sm)"></div>
        <div class="skeleton" style="flex: 2; height: 14px"></div>
        <div class="skeleton" style="flex: 1; height: 14px"></div>
        <div class="skeleton" style="width: 48px; height: 14px"></div>
      </div>
    </div>

    <div v-else-if="resources.length === 0" class="empty-state">
      <h2>{{ t('resources.empty_title') }}</h2>
      <p>{{ t('resources.empty_desc') }}</p>
    </div>

    <div v-else-if="filteredResources.length === 0" class="empty-state">
      <h2>{{ t('resources.quickfilter_empty_title') }}</h2>
      <p>{{ t('resources.quickfilter_empty_desc') }}</p>
    </div>

    <!-- List view: multi-select + bulk delete -->
    <div v-else-if="viewMode === 'list'">
      <div style="display: flex; align-items: center; justify-content: space-between; gap: var(--space-3); flex-wrap: wrap; margin-bottom: var(--space-3)">
        <span class="muted" style="font-size: var(--text-sm)">
          {{ selectedIds.length > 0 ? t('resources.n_selected', { n: selectedIds.length }) : t('resources.select_hint') }}
        </span>
        <button class="btn btn-danger btn-sm" :disabled="selectedIds.length === 0 || bulkDeleting" @click="bulkDelete">
          <Icon name="trash" :size="13" />{{ bulkDeleting ? t('common.loading') : t('resources.btn_delete_selected', { n: selectedIds.length }) }}
        </button>
      </div>
      <div style="overflow-x: auto">
        <table class="table">
          <thead>
            <tr>
              <th style="width: 32px"><input type="checkbox" :checked="allSelected()" @change="toggleSelectAll" /></th>
              <th @click="sortBy('name')" style="cursor: pointer; user-select: none; white-space: nowrap">
                {{ t('resources.th_name') }} <span class="muted" style="font-size: 10px">{{ sortIcon('name') }}</span>
              </th>
              <th @click="sortBy('ip')" style="cursor: pointer; user-select: none; white-space: nowrap">
                {{ t('discovery.th_ip') }} <span class="muted" style="font-size: 10px">{{ sortIcon('ip') }}</span>
              </th>
              <th @click="sortBy('type')" style="cursor: pointer; user-select: none; white-space: nowrap">
                {{ t('discovery.th_type') }} <span class="muted" style="font-size: 10px">{{ sortIcon('type') }}</span>
              </th>
              <th>Ports</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in sortedResources" :key="r.id" @click="toggleSelect(r.id)" style="cursor: pointer"
                :style="isSelected(r.id) ? 'background: var(--surface-2)' : ''">
              <td><input type="checkbox" :checked="isSelected(r.id)" @click.stop="toggleSelect(r.id)" /></td>
              <td>{{ r.name }}</td>
              <td class="mono" style="font-size: var(--text-xs)">{{ r.ip }}</td>
              <td>{{ typeLabels[r.type] || r.type || '—' }}</td>
              <td class="mono" style="font-size: var(--text-xs)">{{ (r.ports || []).length }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <div v-else class="res-grid">
      <div v-for="r in filteredResources" :key="r.id" class="res-card">

        <!-- Card head: icon + identity + actions -->
        <div class="res-card-head">
          <div class="res-type-tile">
            <Icon :name="r.type || 'computer'" :size="22" />
          </div>
          <div class="res-identity">
            <div class="res-name" :title="r.name">{{ r.name }}</div>
            <div class="mono" style="font-size: var(--text-xs); color: var(--fg3)">{{ r.ip }}</div>
            <div v-if="r.mac" class="mono" style="font-size: var(--text-xs); color: var(--fg3)">
              {{ r.mac }}<span v-if="r.vendor"> · {{ r.vendor }}</span>
            </div>
          </div>
          <!-- One action on the card. Deleting moved into the edit dialog:
               the name is the card's point and a discovery-supplied one
               ("Canon MB5450 series") loses exactly the distinguishing half to
               two buttons. Delete is still one click away, still confirmed,
               and still reachable by touch — it is not a hover-only menu. -->
          <div class="res-actions">
            <button class="btn btn-ghost btn-sm" @click="openEdit(r)"><Icon name="edit" :size="13" />{{ t('resources.btn_edit') }}</button>
          </div>
        </div>

        <!-- Description if present -->
        <div v-if="r.description" class="res-desc">{{ r.description }}</div>

        <!-- Ports section -->
        <div class="res-ports-section">
          <div class="res-ports-header">
            <span style="font-size: var(--text-xs); font-weight: 600; color: var(--fg3); text-transform: uppercase; letter-spacing: 0.08em">Ports</span>
            <div style="display: flex; gap: var(--space-2)">
              <button class="btn btn-ghost btn-sm" @click="portFormFor === r.id ? closePortForm() : openPortForm(r.id)">
                {{ portFormFor === r.id ? '✕ ' + t('common.cancel') : t('resources.btn_add_port') }}
              </button>
              <button class="btn btn-ghost btn-sm"
                      :disabled="portGroups.length === 0"
                      ::title="portGroups.length === 0 ? t('resources.group_needed') : ''"
                      @click="groupFormFor === r.id ? closeGroupForm() : openGroupForm(r.id)">
                {{ groupFormFor === r.id ? '✕ ' + t('common.cancel') : '+ ' + t('resources.from_group') }}
              </button>
              <button class="btn btn-ghost btn-sm"
                      @click="portScanFor === r.id ? closePortScan() : openPortScan(r.id)">
                {{ portScanFor !== r.id ? t('resources.btn_port_scan')
                    : (portScanState && portScanState !== 'running') ? '✕ ' + t('resources.port_scan_close')
                    : '✕ ' + t('common.cancel') }}
              </button>
            </div>
          </div>

          <!-- Port-range scan panel (port-scan-range) -->
          <div v-if="portScanFor === r.id" class="res-inline-form">
            <p class="muted" style="margin: 0 0 var(--space-2)">{{ t('resources.port_scan_intro') }}</p>

            <form v-if="!portScanState || portScanState === 'error'" @submit.prevent="startPortScan">
              <div class="res-form-row">
                <div class="field" style="margin: 0; flex: 1">
                  <label>{{ t('resources.port_scan_range_label') }}</label>
                  <input class="input mono" v-model="portScanSpec" :placeholder="t('resources.port_scan_range_ph')" />
                  <span class="muted" style="font-size: var(--text-xs)">{{ t('resources.port_scan_range_hint') }}</span>
                </div>
                <button type="submit" class="btn btn-primary btn-sm" style="align-self: flex-end">
                  {{ t('resources.port_scan_start') }}
                </button>
              </div>
              <div v-if="portScanError" class="error-banner" style="margin-top: var(--space-2)">{{ portScanError }}</div>
            </form>

            <div v-else>
              <div v-if="portScanState === 'running'" class="progress" role="progressbar"
                   :aria-valuenow="portScanProgress.done" :aria-valuemin="0" :aria-valuemax="portScanProgress.total"
                   style="margin-bottom: var(--space-2)">
                <div class="progress-fill" :style="{ width: (portScanProgress.total ? (100 * portScanProgress.done / portScanProgress.total) : 0) + '%' }"></div>
              </div>
              <div style="display: flex; align-items: center; gap: var(--space-2); margin-bottom: var(--space-2)">
                <span class="mono" style="font-size: var(--text-xs)">
                  {{ portScanState === 'running'
                      ? t('resources.port_scan_running', { done: portScanProgress.done, total: portScanProgress.total, found: portScanPorts.length })
                      : portScanState === 'cancelled' ? t('resources.port_scan_cancelled')
                      : t('resources.port_scan_done', { found: portScanPorts.length, total: portScanProgress.total }) }}
                </span>
                <button v-if="portScanState === 'running'" type="button" class="btn btn-ghost btn-sm" @click="cancelPortScan">
                  {{ t('resources.port_scan_cancel') }}
                </button>
              </div>

              <!-- Lives here too, not only in the pre-scan form above: a
                   rejected addScannedPort() (e.g. a genuine conflict the
                   pre-check below didn't catch) used to fail silently once
                   the panel had moved past the form, since this was the
                   form's error banner only. -->
              <div v-if="portScanError" class="error-banner" style="margin-bottom: var(--space-2)">{{ portScanError }}</div>

              <p v-if="portScanState !== 'running' && portScanPorts.length === 0" class="muted" style="font-size: var(--text-xs)">
                {{ t('resources.port_scan_none_found') }}
              </p>

              <div v-if="portScanPorts.length > 0" class="res-port-chips">
                <span v-for="p in portScanPorts" :key="p.port" class="res-port-chip" :title="portScanDetail(p)">
                  <span class="mono" style="font-size: var(--text-xs)">{{ p.port }}/tcp</span>
                  <span style="color: var(--fg2); font-size: var(--text-xs)">{{ p.protocol || p.service || t('resources.port_scan_unnamed') }}</span>
                  <button v-if="!p._added && !p._alreadyKnown" type="button" class="btn btn-ghost btn-sm" style="padding: 0 6px"
                          @click="addScannedPort(p)">{{ t('resources.port_scan_add') }}</button>
                  <span v-else-if="p._added" class="mono" style="font-size: var(--text-xs); color: var(--success-solid)">✓ {{ t('resources.port_scan_added') }}</span>
                  <span v-else class="mono" style="font-size: var(--text-xs); color: var(--fg3)">{{ t('resources.port_scan_known') }}</span>
                </span>
              </div>

              <button v-if="portScanState !== 'running'" type="button" class="btn btn-ghost btn-sm" style="margin-top: var(--space-2)" @click="closePortScan">
                {{ t('resources.port_scan_close') }}
              </button>
            </div>
          </div>

          <!-- Port chips -->
          <div class="res-port-chips" v-if="r.ports.length > 0 || portFormFor !== r.id">
            <span v-if="r.ports.length === 0 && portFormFor !== r.id"
                  style="font-size: var(--text-xs); color: var(--fg3); font-family: var(--font-sans)">
              {{ t('resources.no_ports') }}
            </span>
            <span v-for="p in r.ports" :key="p.id" class="res-port-chip"
                  :class="{ 'res-port-chip-editing': portEditId === p.id }" :title="portTooltip(p)">
              <span class="mono" style="font-size: var(--text-xs)">{{ p.port === 0 ? t('resources.port_all') : (p.portEnd ? p.port + '–' + p.portEnd : p.port) }}/{{ p.transport }}</span>
              <span style="color: var(--fg2); font-size: var(--text-xs)">{{ p.protocol }}</span>
              <!-- A path prefix and a capacity limit change what the port is,
                   not just what it is called, so both are readable without
                   opening anything (#82). -->
              <span v-if="p.pathPrefix" class="res-port-badge mono">{{ p.pathPrefix }}</span>
              <span v-if="p.defaultUser" class="res-port-badge mono">{{ p.defaultUser }}@</span>
              <span v-if="p.alsoSftp" class="res-port-badge">+ SFTP</span>
              <span v-if="p.maxConcurrentUsers != null" class="res-port-badge">
                <span aria-hidden="true">◱</span> {{ t('resources.port_badge_capacity', { n: p.maxConcurrentUsers }) }}
              </span>
              <button class="res-port-edit" @click="openPortEdit(r.id, p)" :title="t('resources.port_edit')"
                      :aria-label="t('resources.port_edit')">✎</button>
              <button class="res-port-remove" @click="deletePort(r.id, p)" :title="t('resources.port_remove')"
                      :aria-label="t('resources.port_remove')">✕</button>
            </span>
          </div>

          <!-- resource-urls-visible: the finished addresses of the web ports -->
          <div v-for="p in r.ports.filter((x) => portUrls(r, x).length)" :key="'u' + p.id" class="res-port-urls">
            <div v-for="(u, i) in portUrls(r, p)" :key="i" style="display: flex; align-items: center; gap: var(--space-2); font-size: var(--text-xs)">
              <span v-if="u.label" style="color: var(--fg3)">{{ u.label }}</span>
              <span class="mono" style="user-select: all; overflow-wrap: anywhere; flex: 1 1 200px; min-width: 0">{{ u.url }}</span>
              <button type="button" class="btn btn-ghost btn-sm" :aria-label="t('resources.url_copy')" @click="copyUrl(u.url)">
                {{ copiedUrl === u.url ? t('resources.url_copied') : t('resources.url_copy') }}
              </button>
            </div>
          </div>
          <div v-if="r.dnsWildcard && r.dnsName && r.ports.some((x) => portUrls(r, x).length)" class="field-hint">{{ t('resources.url_wildcard_hint', { name: r.dnsName }) }}</div>

          <!-- Add port form -->
          <div v-if="portFormFor === r.id" class="res-inline-form">
            <form @submit.prevent="submitPort">
              <div v-if="portForm.allPorts" class="field-hint" style="margin-bottom: var(--space-2)">{{ t('resources.hint_all_ports') }}</div>
              <div v-if="allPortsWarning()" class="callout callout-warning" style="margin-bottom: var(--space-3)">{{ allPortsWarning() }}</div>
              <div class="res-form-row">
                <div class="field" style="margin: 0">
                  <label style="display: flex; align-items: center; gap: var(--space-2)">
                    <input type="checkbox" v-model="portForm.allPorts" style="width: auto; margin: 0" />
                    {{ t('resources.field_all_ports') }}
                  </label>
                  <input v-if="!portForm.allPorts" class="input mono" type="number" min="1" max="65535" v-model="portForm.port" :required="!portForm.allPorts" placeholder="22" style="width: 100px; margin-top: var(--space-1)" />
                  <span v-else class="mono" style="display: inline-block; padding: 6px 10px; background: var(--surface-2); border-radius: var(--radius-sm); font-size: var(--text-xs); margin-top: var(--space-1)">{{ t('resources.port_all') }}</span>
                </div>
                <div v-if="!portForm.allPorts" class="field" style="margin: 0">
                  <label>bis Port (opt.)</label>
                  <input class="input mono" type="number" min="2" max="65535" v-model="portForm.portEnd" placeholder="–" style="width: 90px" />
                </div>
                <div class="field" style="margin: 0">
                  <label>Transport</label>
                  <select class="select" v-model="portForm.transport" style="width: 90px">
                    <option value="tcp">tcp</option>
                    <option value="udp">udp</option>
                    <option value="both">both</option>
                  </select>
                </div>
                <div class="field" style="margin: 0">
                  <label>Protokoll</label>
                  <select class="select" v-model="portForm.protocol" required style="width: 130px">
                    <option value="">—</option>
                    <option>RDP</option>
                    <option>VNC</option>
                    <option>SSH</option>
                    <option>SFTP</option>
                    <option>HTTP</option>
                    <option>HTTPS</option>
                    <option>SMB</option>
                    <option>PRINT</option>
                    <option>X11</option>
                    <option>POSTGRES</option>
                    <option>MYSQL</option>
                    <option>MARIADB</option>
                    <option>KAFKA</option>
                    <option>NATS</option>
                    <option>EMS</option>
                    <option>HOMEASSISTANT</option>
                    <option>IOBROKER</option>
                    <option>CUSTOM</option>
                  </select>
                </div>
                <div class="field" style="margin: 0; flex: 1">
                  <label>Label (optional)</label>
                  <input class="input" v-model="portForm.label" :placeholder="t('resources.port_label_ph')" />
                </div>
                <div v-if="portForm.protocol === 'HTTP' || portForm.protocol === 'HTTPS'" class="field" style="margin: 0; flex: 1">
                  <label>{{ t('resources.label_path_prefix') }}</label>
                  <input class="input mono" v-model="portForm.pathPrefix" placeholder="/admin" />
                </div>
                <!-- ssh-default-user: a login name only. Shown for SSH and SFTP, where the portal link carries it. -->
                <div v-if="portForm.protocol === 'SSH' || portForm.protocol === 'SFTP'" class="field" style="margin: 0; flex-basis: 100%">
                  <label>{{ t('resources.label_default_user') }}</label>
                  <input class="input mono" v-model="portForm.defaultUser" maxlength="64" autocomplete="off" placeholder="deploy" />
                  <div class="field-hint">{{ t('resources.hint_default_user') }}</div>
                  <!-- port-also-sftp: SFTP rides on SSH, so one port can offer both links. -->
                  <label v-if="portForm.protocol === 'SSH'" style="display: flex; align-items: center; gap: var(--space-2); margin-top: var(--space-2)">
                    <input type="checkbox" v-model="portForm.alsoSftp" />
                    <span>{{ t('resources.also_sftp') }}</span>
                  </label>
                </div>
                <!-- port-multi-links: further links of a web port (several applications behind one
                     address, told apart by name and path). The scheme is the port's own. -->
                <div v-if="portForm.protocol === 'HTTP' || portForm.protocol === 'HTTPS'" class="field" style="margin: 0; flex-basis: 100%">
                  <label>{{ t('resources.label_more_links') }}</label>
                  <div v-for="(l, i) in portForm.links" :key="i" style="display: flex; flex-wrap: wrap; gap: var(--space-2); margin-bottom: var(--space-2)">
                    <input class="input" style="flex: 1 1 140px; min-width: 0" v-model="l.label" maxlength="64" :placeholder="t('resources.more_link_label_ph')" />
                    <select class="input" style="flex: 1 1 180px; min-width: 0" v-model="l.host" :aria-label="t('resources.label_link_host')">
                      <option value="">{{ t('resources.more_link_host_port') }}</option>
                      <option value="ip">{{ t('resources.link_host_ip') }}</option>
                      <option v-if="portLinkFqdn()" value="@fqdn">{{ portLinkFqdn() }}</option>
                      <option v-for="n in portLinkNames()" :key="n" :value="n">{{ n }}</option>
                      <option v-if="portLinkWildcardBase() || l.host === '@sub'" value="@sub">{{ t('resources.link_host_sub', { name: l.subBase || portLinkWildcardBase() }) }}</option>
                    </select>
                    <input v-if="l.host === '@sub'" class="input mono" style="flex: 1 1 120px; min-width: 0" v-model="l.sub" maxlength="63" placeholder="auth" :aria-label="t('resources.link_sub_label')" />
                    <input class="input mono" style="flex: 1 1 120px; min-width: 0" v-model="l.path" placeholder="/app" />
                    <button type="button" class="btn btn-ghost btn-sm" :aria-label="t('resources.more_link_remove')" @click="removePortLink(i)">✕</button>
                  </div>
                  <button type="button" class="btn btn-ghost btn-sm" :disabled="portForm.links.length >= 20" @click="addPortLink">
                    {{ t('resources.more_link_add') }}
                  </button>
                  <div class="field-hint">{{ t('resources.more_link_hint') }}</div>
                </div>
                <div v-if="portLinkNames().length || portLinkFqdn()" class="field" style="margin: 0; flex: 1">
                  <label>{{ t('resources.label_link_host') }}</label>
                  <select class="input" v-model="portForm.linkHost">
                    <option value="">{{ t('resources.link_host_inherit') }}</option>
                    <option value="ip">{{ t('resources.link_host_ip') }}</option>
                    <option v-if="portLinkFqdn()" value="@fqdn">{{ portLinkFqdn() }}</option>
                    <option v-for="n in portLinkNames()" :key="n" :value="n">{{ n }}</option>
                    <option v-if="portLinkWildcardBase() || portForm.linkHost === '@sub'" value="@sub">{{ t('resources.link_host_sub', { name: portForm.linkSubBase || portLinkWildcardBase() }) }}</option>
                  </select>
                  <input v-if="portForm.linkHost === '@sub'" class="input mono" style="margin-top: var(--space-2)" v-model="portForm.linkSub" maxlength="63" placeholder="auth" :aria-label="t('resources.link_sub_label')" />
                </div>

              </div>
              <!-- Exclusive capacity (#72). Left empty, the port behaves
                   exactly as before: a grant alone reaches it. -->
              <div style="display: flex; gap: var(--space-3); flex-wrap: wrap; align-items: flex-start; margin-top: var(--space-3)">
                <div class="field" style="margin: 0; flex: 1; min-width: 180px">
                  <label for="portMaxUsers">{{ t('resources.field_capacity') }} <span style="color:var(--fg3); font-weight:400">(optional)</span></label>
                  <input id="portMaxUsers" class="input mono" type="number" min="1" step="1"
                         v-model="portForm.maxConcurrentUsers"
                         :placeholder="t('resources.field_capacity_ph')" />
                </div>
                <div v-if="portForm.maxConcurrentUsers" class="field" style="margin: 0; flex: 1; min-width: 180px">
                  <label for="portMaxRsv">{{ t('resources.field_max_reservation') }} <span style="color:var(--fg3); font-weight:400">(optional)</span></label>
                  <input id="portMaxRsv" class="input mono" type="number" min="5" step="5"
                         v-model="portForm.maxReservationMinutes"
                         :placeholder="t('resources.field_max_reservation_ph')" />
                </div>
              </div>
              <div class="field-hint" style="margin-top: var(--space-1)">{{ t('resources.field_capacity_hint') }}</div>
              <template v-if="portForm.maxConcurrentUsers">
                <label style="display: inline-flex; align-items: center; gap: var(--space-2); cursor: pointer; user-select: none; margin-top: var(--space-2); font-family: var(--font-sans); font-size: var(--text-sm); color: var(--fg1); font-weight: 500; text-transform: none; letter-spacing: 0">
                  <input type="checkbox" v-model="portForm.autoApproveReservations" style="width: 16px; height: 16px; accent-color: var(--accent); margin: 0" />
                  <span>{{ t('resources.field_auto_approve_label') }}</span>
                </label>
                <div class="field-hint" style="margin-top: var(--space-1)">{{ t('resources.field_auto_approve_hint') }}</div>
              </template>
              <!-- RDP options travel with every submit, so an edit cannot
                   silently clear them — see portForm in data().
                   Scope matters and is stated in the copy: these are enforced
                   for the browser session, which Islandr proxies, and are only
                   a default in the downloaded .rdp, which the native client
                   can override. Claiming otherwise would be a promise the hub
                   cannot keep. -->
              <template v-if="portForm.protocol === 'RDP'">
                <div class="field" style="margin: var(--space-3) 0 0; min-width: 180px; max-width: 260px">
                  <label for="portRdpMode">{{ t('resources.field_rdp_access_mode') }}</label>
                  <select id="portRdpMode" class="select" v-model="portForm.rdpAccessMode">
                    <option value="native">{{ t('resources.rdp_mode_native') }}</option>
                    <option value="web-only">{{ t('resources.rdp_mode_web_only') }}</option>
                  </select>
                </div>
                <div style="margin-top: var(--space-3)">
                  <label class="eyebrow" style="display: block; margin-bottom: var(--space-2)">{{ t('resources.rdp_redirects_title') }}</label>
                  <div style="display: flex; gap: var(--space-4); flex-wrap: wrap; align-items: center">
                    <label style="display: inline-flex; align-items: center; gap: var(--space-2); cursor: pointer; font-family: var(--font-sans); font-size: var(--text-sm); color: var(--fg1); font-weight: 500; text-transform: none; letter-spacing: 0">
                      <input type="checkbox" v-model="portForm.rdpClipboard" style="width: 16px; height: 16px; accent-color: var(--accent); margin: 0" />
                      <span>{{ t('resources.field_rdp_clipboard') }}</span>
                    </label>
                    <label style="display: inline-flex; align-items: center; gap: var(--space-2); cursor: pointer; font-family: var(--font-sans); font-size: var(--text-sm); color: var(--fg1); font-weight: 500; text-transform: none; letter-spacing: 0">
                      <input type="checkbox" v-model="portForm.rdpFileTransfer" style="width: 16px; height: 16px; accent-color: var(--accent); margin: 0" />
                      <span>{{ t('resources.field_rdp_file_transfer') }}</span>
                    </label>
                  </div>
                  <div class="field-hint" style="margin-top: var(--space-1)">
                    {{ portForm.rdpAccessMode === 'web-only'
                        ? t('resources.rdp_redirects_hint_web')
                        : t('resources.rdp_redirects_hint_native') }}
                  </div>
                </div>
              </template>
              <div v-if="portForm.protocol === 'RDP' && !ironRdpEnabled" class="callout callout-info" style="margin-top: var(--space-3)">
                {{ t('resources.iron_rdp_disabled_hint') }}
                <router-link :to="{ name: 'settings' }">{{ t('resources.iron_rdp_disabled_link') }}</router-link>
              </div>
              <div v-if="portError" class="error-banner" style="margin-top: var(--space-3)">{{ portError }}</div>
              <!-- At the bottom, below every field it writes: capacity and the
                   RDP options are saved by this button too, and a button above
                   them reads as if they were not. -->
              <div style="display: flex; gap: var(--space-2); margin-top: var(--space-4)">
                <button type="submit" class="btn btn-primary btn-sm">{{ portEditId ? t('common.save') : t('resources.add_btn') }}</button>
                <button type="button" class="btn btn-ghost btn-sm" @click="closePortForm()">{{ t('common.cancel') }}</button>
              </div>
            </form>
          </div>

          <!-- Group apply form -->
          <div v-if="groupFormFor === r.id" class="res-inline-form">
            <form @submit.prevent="applyGroup">
              <div class="res-form-row">
                <div class="field" style="margin: 0; min-width: 220px">
                  <label>{{ t('resources.port_group') }}</label>
                  <select class="select" v-model="selectedGroupId" required>
                    <option v-for="g in portGroups" :key="g.id" :value="g.id">{{ g.name }}</option>
                  </select>
                </div>
                <div style="flex: 1; align-self: flex-end; font-size: var(--text-xs); color: var(--fg3); font-family: var(--font-sans); padding-bottom: 8px">
                  <span v-if="selectedGroupMembers().length === 0">{{ t('resources.group_empty') }}</span>
                  <span v-else>
                    {{ t('resources.group_adds') }}
                    <span v-for="(m, i) in selectedGroupMembers()" :key="m.id">
                      <span class="mono">{{ m.port === 0 ? t('resources.port_all') : (m.portEnd ? m.port + '–' + m.portEnd : m.port) }}/{{ m.transport }}</span>{{ i < selectedGroupMembers().length - 1 ? ', ' : '' }}
                    </span>
                  </span>
                </div>
                <div style="align-self: flex-end">
                  <button type="submit" class="btn btn-primary btn-sm" :disabled="!selectedGroupId || selectedGroupMembers().length === 0">{{ t('resources.btn_apply') }}</button>
                </div>
              </div>
              <div v-if="groupApplyInfo" class="callout callout-info" style="margin-top: var(--space-3)"><div>{{ groupApplyInfo }}</div></div>
              <div v-if="groupError" class="error-banner" style="margin-top: var(--space-3)">{{ groupError }}</div>
            </form>
          </div>
        </div>
      </div>
    </div>

    <!-- Create / Edit modal -->
    <div v-if="modal" class="modal-backdrop" @click.self="closeModal">
      <div class="modal modal-lg">
        <div class="modal-header">
          <h2>{{ modal === 'create' ? t('resources.modal_create') : t('resources.modal_edit') }}</h2>
          <button class="btn btn-ghost btn-sm" @click="closeModal">✕</button>
        </div>
        <form @submit.prevent="submit">
          <div class="modal-body">
            <div v-if="formError" class="error-banner" style="margin-bottom: var(--space-4)">{{ formError }}</div>

            <!-- Type selector as visual grid -->
            <div class="field" style="margin-bottom: var(--space-5)">
              <label>{{ t('resources.field_type') }}</label>
              <div class="res-type-grid">
                <label v-for="opt in [
                  {v:'computer',   l: t('resources.type_computer')},
                  {v:'router',     l: t('resources.type_router')},
                  {v:'accesspoint',l: t('resources.type_accesspoint')},
                  {v:'printer',    l: t('resources.type_printer')},
                  {v:'nas',        l: t('resources.type_nas')},
                  {v:'camera',     l: t('resources.type_camera')},
                  {v:'iot',        l: t('resources.type_iot')},
                  {v:'virt-host',  l: t('resources.type_virt')},
                  {v:'rackserver', l: t('resources.type_rackserver')},
                  {v:'kvm',        l: t('resources.type_kvm')},
                  {v:'management', l: t('resources.type_mgmt')},
                  {v:'other',      l: t('resources.type_other')},
                ]" :key="opt.v" class="res-type-option" :class="{ active: form.type === opt.v }">
                  <input type="radio" :value="opt.v" v-model="form.type" style="position:absolute;opacity:0;pointer-events:none" />
                  <Icon :name="opt.v" :size="20" />
                  <span>{{ opt.l }}</span>
                </label>
              </div>
            </div>

            <div style="display: grid; grid-template-columns: 1fr 180px; gap: var(--space-4); margin-bottom: var(--space-4)">
              <div class="field" style="margin: 0">
                <label for="resName">{{ t('resources.field_name') }}</label>
                <input id="resName" class="input" v-model="form.name" required :placeholder="t('resources.field_name_ph')" />
              </div>
              <div class="field" style="margin: 0">
                <label for="resIp">{{ t('resources.field_ip') }}</label>
                <input id="resIp" class="input mono" v-model="form.ip" required :placeholder="t('resources.field_ip_ph')" />
              </div>
            </div>

            <div class="field" style="margin: 0 0 var(--space-4)">
              <label for="resIp6">{{ t('resources.field_ip6') }} <span style="color:var(--fg3); font-weight:400">(optional)</span></label>
              <input id="resIp6" class="input mono" v-model="form.ip6" placeholder="fd00::5" />
              <div class="field-hint">{{ t('resources.field_ip6_hint') }}</div>
            </div>

            <div class="field" style="margin: 0">
              <label for="resDesc">{{ t('resources.field_desc') }} <span style="color:var(--fg3); font-weight:400">(optional)</span></label>
              <textarea id="resDesc" class="textarea" rows="2" v-model="form.description" :placeholder="t('resources.field_desc_ph')"></textarea>
            </div>

            <div class="field" style="margin: var(--space-4) 0 0">
              <label for="resDnsName">{{ t('resources.field_dns_name') }} <span style="color:var(--fg3); font-weight:400">(optional)</span></label>
              <input id="resDnsName" class="input mono" v-model="form.dnsName" :placeholder="dnsNameSuggestion || t('resources.field_dns_name_ph')" />
              <div v-if="dnsNameSuggestion" class="field-hint" style="display:flex; align-items:center; gap: var(--space-2)">
                <span>{{ t('resources.field_dns_name_suggestion', { name: dnsNameSuggestion }) }}</span>
                <button type="button" class="btn btn-ghost btn-sm" style="padding: 0 var(--space-2); height: auto; min-height: 0; line-height: 1.6"
                        @click="acceptDnsNameSuggestion">{{ t('resources.field_dns_name_accept') }}</button>
              </div>
              <div class="field-hint">{{ t('resources.field_dns_name_hint') }}</div>
              <label v-if="form.dnsName" style="display: inline-flex; align-items: center; gap: var(--space-2); cursor: pointer; user-select: none; margin-top: var(--space-2); font-family: var(--font-sans); font-size: var(--text-sm); color: var(--fg1); font-weight: 500; text-transform: none; letter-spacing: 0">
                <input type="checkbox" v-model="form.dnsFlat" style="width: 16px; height: 16px; accent-color: var(--accent); margin: 0" />
                <span>{{ t('resources.field_dns_flat_label') }}</span>
              </label>
              <div v-if="form.dnsName" class="field-hint" style="margin-top: var(--space-1)">{{ t('resources.field_dns_flat_hint') }}</div>
              <template v-if="form.dnsName">
                <label for="resDnsAliases" style="margin-top: var(--space-3)">{{ t('resources.field_dns_aliases') }} <span style="color:var(--fg3); font-weight:400">(optional)</span></label>
                <input id="resDnsAliases" class="input mono" v-model="form.dnsAliasesText" :placeholder="t('resources.field_dns_aliases_ph')" />
                <div class="field-hint">{{ t('resources.field_dns_aliases_hint') }}</div>
                <label style="display: inline-flex; align-items: center; gap: var(--space-2); cursor: pointer; user-select: none; margin-top: var(--space-2); font-family: var(--font-sans); font-size: var(--text-sm); color: var(--fg1); font-weight: 500; text-transform: none; letter-spacing: 0">
                  <input type="checkbox" v-model="form.dnsWildcard" style="width: 16px; height: 16px; accent-color: var(--accent); margin: 0" />
                  <span>{{ t('resources.field_dns_wildcard_label') }}</span>
                </label>
                <div class="field-hint" style="margin-top: var(--space-1)">{{ t('resources.field_dns_wildcard_hint') }}</div>
              </template>
            </div>

            <div v-if="isExternalSite()" class="field" style="margin: var(--space-4) 0 0">
              <label for="resLinkFqdn">{{ t('resources.field_link_fqdn') }} <span style="color:var(--fg3); font-weight:400">(optional)</span></label>
              <input id="resLinkFqdn" class="input mono" v-model="form.linkFqdn" :placeholder="t('resources.field_link_fqdn_ph')" />
              <div class="field-hint">{{ t('resources.field_link_fqdn_hint') }}</div>
            </div>

            <div class="field" style="margin: var(--space-4) 0 0">
              <label for="resMac">{{ t('resources.field_mac') }} <span style="color:var(--fg3); font-weight:400">(optional)</span></label>
              <div style="display: flex; gap: var(--space-2); align-items: center">
                <input id="resMac" class="input mono" v-model="form.mac" :placeholder="t('resources.field_mac_ph')" style="flex: 1" />
                <button v-if="editId" type="button" class="btn btn-ghost btn-sm" :disabled="identifying" @click="identifyResource">
                  {{ identifying ? t('resources.identify_running') : t('resources.btn_identify') }}
                </button>
              </div>
              <div v-if="identifiedVendor" class="field-hint">{{ t('resources.field_vendor_of', { vendor: identifiedVendor }) }}</div>
              <div v-if="identifyResult && identifyResult.hostname" class="field-hint" style="display:flex; align-items:center; gap: var(--space-2)">
                <span>{{ t('resources.identify_hostname_suggestion', { name: identifyResult.hostname }) }}</span>
                <button type="button" class="btn btn-ghost btn-sm" style="padding: 0 var(--space-2); height: auto; min-height: 0; line-height: 1.6"
                        @click="acceptIdentifiedName">{{ t('resources.field_dns_name_accept') }}</button>
              </div>
              <div v-else-if="identifyResult" class="field-hint">{{ t('resources.identify_nothing_found') }}</div>
            </div>

          </div>
          <div class="modal-footer">
            <button v-if="modal === 'edit'" type="button" class="btn btn-danger modal-footer-left"
                    @click="deleteFromEdit()"><Icon name="trash" :size="14" />{{ t('resources.btn_delete') }}</button>
            <button type="button" class="btn btn-ghost" @click="closeModal">{{ t('common.cancel') }}</button>
            <button type="submit" class="btn btn-primary" :disabled="submitting">
              {{ submitting ? t('resources.btn_saving') : t('resources.btn_save') }}
            </button>
          </div>
        </form>
      </div>
    </div>

    <!-- Device discovery scan (ADR-0014) -->
    <div v-if="scanOpen" class="modal-backdrop" @click.self="closeScan">
      <div class="modal modal-xl">
        <div class="modal-header">
          <h2>{{ t('discovery.title') }}</h2>
          <button class="btn btn-ghost btn-sm" @click="closeScan">✕</button>
        </div>
        <div class="modal-body">
          <template v-if="scanState === 'consent'">
            <p style="font-size: var(--text-sm); color: var(--fg1); margin-bottom: var(--space-2)">
              {{ t('discovery.consent', { cidr: site ? site.cidr : '' }) }}
            </p>
            <p class="field-hint" style="margin: 0">{{ t('discovery.consent_hint') }}</p>

          <!-- Issue #74: with no DNS server on this network, both reverse-DNS
               steps of the scan are dead — the hub's own resolver knows
               nothing about a network reached through a gateway — so only
               self-reported names come back and everything else imports as
               "computer-<octet>". Said here, and fixable here. -->
          <div v-if="siteHasNoDnsServer" class="callout callout-warning" style="margin-top: var(--space-3)">
            <div style="width: 100%">
              <strong>{{ t('discovery.no_dns_title') }}</strong>
              <p style="margin: var(--space-2) 0 var(--space-3)">{{ t('discovery.no_dns_body') }}</p>
              <div style="display: flex; gap: var(--space-2); align-items: center; flex-wrap: wrap">
                <input class="input mono" style="width: 170px" v-model="scanDnsInput"
                       :placeholder="t('sites.field_dns_server_ph')"
                       :aria-label="t('sites.field_dns_server')" />
                <button v-if="scanDnsSuggestion" type="button" class="btn btn-ghost btn-sm"
                        @click="scanDnsInput = scanDnsSuggestion">
                  {{ t('sites.field_dns_server_suggestion', { ip: scanDnsSuggestion }) }}
                </button>
                <button type="button" class="btn btn-secondary btn-sm"
                        :disabled="scanDnsSaving || !scanDnsInput.trim()"
                        @click="saveScanDnsServer">
                  {{ scanDnsSaving ? t('common.saving') : t('common.save') }}
                </button>
              </div>
              <div v-if="scanDnsError" class="error-banner" style="margin-top: var(--space-2)">{{ scanDnsError }}</div>
            </div>
          </div>
          </template>

          <template v-else-if="scanState === 'running'">
            <div v-if="scanSources.length" style="margin-bottom: var(--space-3); font-size: var(--text-sm); line-height: 1.6; display: grid; grid-template-columns: auto 1fr; gap: var(--space-1) var(--space-3)">
              <template v-if="scanActiveSources.length">
                <span style="color: var(--fg1); white-space: nowrap"><Icon name="check" :size="14" /> {{ t('discovery.src_active') }}</span>
                <span style="color: var(--fg1)">{{ scanActiveSources.join(' · ') }}</span>
              </template>
              <template v-for="(g, i) in scanInactiveSources" :key="g.reason">
                <span style="color: var(--fg3); white-space: nowrap">
                  <template v-if="i === 0"><Icon name="unlink" :size="14" /> {{ t('discovery.src_inactive') }}</template>
                </span>
                <span style="color: var(--fg3)">{{ g.names }} — {{ g.why }}</span>
              </template>
            </div>

            <div class="progress" role="progressbar" :aria-valuenow="scanProgress.done" :aria-valuemin="0" :aria-valuemax="scanProgress.total">
              <div class="progress-fill" :style="{ width: scanProgressPct + '%' }"></div>
            </div>
            <div style="display: flex; justify-content: space-between; align-items: baseline; gap: var(--space-2); margin-top: var(--space-2)">
              <p class="muted" style="margin: 0">{{ t('discovery.running_hint') }}</p>
              <p class="mono" style="margin: 0; font-size: var(--text-sm); color: var(--fg1); white-space: nowrap">{{ t('discovery.running', { done: scanProgress.done, total: scanProgress.total }) }} · {{ t('discovery.found', { n: scanFound }) }}</p>
            </div>

            <div v-if="scanLiveHosts.length" class="table-scroll" style="margin-top: var(--space-3); --table-scroll-max: 40vh">
              <table class="table">
                <thead>
                  <tr>
                    <th>{{ t('discovery.th_ip') }}</th>
                    <th>{{ t('discovery.th_ports') }}</th>
                    <th>{{ t('discovery.th_type') }}</th>
                    <th>{{ t('discovery.th_name') }}</th>
                    <th>{{ t('discovery.th_vendor') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="h in scanLiveHosts" :key="h.ip" :style="h.alreadyRegistered ? 'opacity: 0.5' : ''">
                    <td class="mono">
                      {{ h.ip }}
                      <span v-if="h.alreadyRegistered" class="field-hint"> · {{ t('discovery.registered') }}</span>
                    </td>
                    <td class="mono">{{ h.openPorts.join(', ') || '—' }}</td>
                    <td>{{ typeLabels[h.typeGuess] || h.typeGuess || '—' }}</td>
                    <td>{{ suggestName(h) }}</td>
                    <td>{{ h.vendor || '—' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </template>

          <template v-else-if="scanState === 'error'">
            <div class="error-banner">{{ scanError }}</div>
            <p v-if="scanCanForce" class="field-hint" style="margin: var(--space-2) 0 0">{{ t('discovery.force_hint') }}</p>
          </template>

          <template v-else-if="scanState === 'done' || scanState === 'cancelled'">
            <div v-if="scanError" class="error-banner" style="margin-bottom: var(--space-3)">{{ scanError }}</div>
            <div v-if="scanState === 'cancelled'" class="callout callout-warning">
              <span>{{ t('discovery.cancelled_partial', { done: scanProgress.done, total: scanProgress.total }) }}</span>
            </div>
            <!-- Also after the scan (#74): this is the moment the admin is
                 looking at a column full of "computer-<octet>" and can see
                 what it cost. Setting it here offers the re-scan directly. -->
            <div v-if="siteHasNoDnsServer" class="callout callout-warning">
              <div style="width: 100%">
                <strong>{{ t('discovery.no_dns_title') }}</strong>
                <p style="margin: var(--space-2) 0 var(--space-3)">{{ t('discovery.no_dns_after') }}</p>
                <div style="display: flex; gap: var(--space-2); align-items: center; flex-wrap: wrap">
                  <input class="input mono" style="width: 170px" v-model="scanDnsInput"
                         :placeholder="t('sites.field_dns_server_ph')"
                         :aria-label="t('sites.field_dns_server')" />
                  <button v-if="scanDnsSuggestion" type="button" class="btn btn-ghost btn-sm"
                          @click="scanDnsInput = scanDnsSuggestion">
                    {{ t('sites.field_dns_server_suggestion', { ip: scanDnsSuggestion }) }}
                  </button>
                  <button type="button" class="btn btn-secondary btn-sm"
                          :disabled="scanDnsSaving || !scanDnsInput.trim()"
                          @click="saveScanDnsServer">
                    {{ scanDnsSaving ? t('common.saving') : t('common.save') }}
                  </button>
                </div>
                <div v-if="scanDnsError" class="error-banner" style="margin-top: var(--space-2)">{{ scanDnsError }}</div>
              </div>
            </div>
            <!-- Saved during this dialog: offer the re-scan rather than
                 leaving the admin with a result they now know is incomplete. -->
            <div v-else-if="scanDnsJustSaved" class="callout callout-info">
              <div>
                {{ t('discovery.dns_set_rescan') }}
                <button type="button" class="btn btn-secondary btn-sm" style="margin-left: var(--space-3)"
                        @click="rescanAfterDnsChange">{{ t('discovery.rescan_btn') }}</button>
              </div>
            </div>
            <div v-if="scanHosts.length === 0" class="muted">{{ t('discovery.none') }}</div>
            <template v-else>
              <div style="display: flex; justify-content: space-between; align-items: center; gap: var(--space-3); flex-wrap: wrap; margin-bottom: var(--space-3)">
                <p class="field-hint" style="margin: 0">{{ t('discovery.summary', { new: scanNewCount(), known: scanKnownCount() }) }}</p>
                <label style="display: flex; align-items: center; gap: var(--space-2); font-size: var(--text-sm); color: var(--fg1)">
                  <input type="checkbox" v-model="adoptPorts" />
                  {{ t('discovery.adopt_ports') }}
                </label>
              </div>
            <div class="table-scroll">
              <table class="table">
                <thead>
                  <tr>
                    <th style="width: 32px"></th>
                    <th>{{ t('discovery.th_ip') }}</th>
                    <th>{{ t('discovery.th_ports') }}</th>
                    <th>{{ t('discovery.th_type') }}</th>
                    <th>{{ t('discovery.th_name') }}</th>
                    <th>{{ t('resources.field_mac') }}</th>
                    <th>{{ t('discovery.th_vendor') }}</th>
                    <th>{{ t('resources.field_dns_name') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="h in scanHosts" :key="h.ip" :style="h.alreadyRegistered ? 'opacity: 0.5' : ''">
                    <td><input type="checkbox" v-model="h._selected" :disabled="h.alreadyRegistered" /></td>
                    <td class="mono">
                      {{ h.ip }}
                      <span v-if="h.alreadyRegistered" class="muted" style="font-size: var(--text-xs)"> · {{ t('discovery.registered') }}</span>
                      <div v-if="h.hostname" class="muted" style="font-family: var(--font-mono); font-size: var(--text-xs)">{{ h.hostname }}</div>
                    </td>
                    <td class="mono" style="font-size: var(--text-xs)">{{ h.openPorts.length ? h.openPorts.join(', ') : '—' }}</td>
                    <td>
                      <select class="select" v-model="h._type" :disabled="h.alreadyRegistered" style="width: 130px">
                        <option v-for="(label, val) in typeLabels" :key="val" :value="val">{{ label }}</option>
                      </select>
                    </td>
                    <td><input class="input" v-model="h._name" :disabled="h.alreadyRegistered" style="width: 170px" /></td>
                    <td><input class="input mono" v-model="h._mac" :disabled="h.alreadyRegistered" style="width: 130px" :placeholder="t('resources.field_mac_ph')" /></td>
                    <td class="muted" style="font-size: var(--text-xs)">{{ h.vendor || '—' }}</td>
                    <td><input class="input mono" v-model="h._dnsName" :disabled="h.alreadyRegistered" style="width: 150px" :placeholder="t('resources.field_dns_name_ph')" /></td>
                  </tr>
                </tbody>
              </table>
            </div>
            </template>
          </template>
        </div>
        <div class="modal-footer">
          <button v-if="scanState !== 'running'" type="button" class="btn btn-ghost" @click="closeScan">{{ t('common.cancel') }}</button>
          <button v-else type="button" class="btn btn-secondary" @click="abortScan">{{ t('discovery.abort_btn') }}</button>
          <button v-if="scanState === 'consent'" type="button" class="btn btn-primary" @click="startScan()">{{ t('discovery.start_btn') }}</button>
          <button v-if="scanState === 'error' && scanCanForce" type="button" class="btn btn-primary" @click="startScan(true)">
            {{ t('discovery.force_btn') }}
          </button>
          <button v-else-if="(scanState === 'done' || scanState === 'cancelled') && scanHosts.length > 0" type="button" class="btn btn-primary"
                  :disabled="importing || scanSelectedCount() === 0" @click="importScan">
            {{ importing ? t('discovery.importing') : t('discovery.import_btn', { n: scanSelectedCount() }) }}
          </button>
        </div>
      </div>
    </div>
  `,
});
