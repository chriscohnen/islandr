import { defineComponent } from "vue";
import { peerModalMixin, peerModalTemplate } from "/js/peerModal.js";
import Avatar from "/js/Avatar.js";
import { Icon } from "/js/Icons.js";
import { t, locale, relativeTime, formatDate, formatDay } from "/js/i18n.js";
import { onEscape, onSlashFocus } from "/js/keyboard.js";
import { confirmDialog } from "/js/confirmDialog.js";
import { useModalA11y } from "/js/modalA11y.js";
import ActionMenu from "/js/ActionMenu.js";

// User management. Each row gets a "+ Peer" button that opens the shared
// peer-create modal, and a menu for everything else. The full peer list across all users lives in PeersView.
export default defineComponent({
  name: "UsersView",
  props: {
    retention: { type: String, default: "never" },
    googleWsAvailable: { type: Boolean, default: false },
  },
  mixins: [peerModalMixin],
  components: { Avatar, Icon, ActionMenu },
  data() {
    return {
      users: [],
      loading: true,
      error: null,
      info: null,
      quickFilter: "", // matches against display name, nickname, real name, or email — substring, case-insensitive
      usersSortKey: null,  // null = server order (creation order); 'name' | 'email' | 'peerCount'
      usersSortDir: 1,     // 1 = asc, -1 = desc
      newUser: { name: "", email: "" },
      submitting: false,
      lang: locale.current,
      editingNicknameId: null,
      nicknameInput: "",
      editingNameId: null, // local (non-SSO) accounts only — see startNameEdit
      nameInput: "",
      editingEmailId: null,
      emailInput: "",
      passwordUser: null,
      passwordInput: "",
      passwordShown: false,
      passwordSaving: false,
      passwordError: null,
      // Access deadline (#53) — a dialog rather than an inline cell: the
      // consequences of setting it need saying where the date is chosen, and
      // that does not fit a table row.
      validUntilUser: null,
      validUntilInput: "",
      validUntilSaving: false,
      // user-enable-restores-peers: enabling a user lists their switched-off devices
      restoreUser: null,
      restorePeers: [],
      restoreSelected: new Set(),
      restoreSaving: false,
      // Google Workspace import dialog
      gwsOpen: false,
      gwsLoading: false,
      gwsError: null,
      gwsUsers: [],
      gwsConfigured: false,
      gwsSelected: new Set(),
      gwsImporting: false,
      gwsResult: null,
    };
  },
  computed: {
    _lang() { return locale.current; },
    modalUserName() {
      const u = this.users.find((x) => x.id === this.modalUserId);
      return u ? `${u.displayName} (${u.email})` : null;
    },
    filteredUsers() {
      const q = this.quickFilter.trim().toLowerCase();
      if (!q) return this.users;
      return this.users.filter((u) =>
        (u.displayName || "").toLowerCase().includes(q)
        || (u.nickname || "").toLowerCase().includes(q)
        || (u.name || "").toLowerCase().includes(q)
        || (u.email || "").toLowerCase().includes(q));
    },
    // Sorted on top of the quick filter rather than instead of it, so typing
    // into the search box never resets whichever column order was chosen.
    sortedFilteredUsers() {
      if (!this.usersSortKey) return this.filteredUsers;
      const key = this.usersSortKey;
      const dir = this.usersSortDir;
      const list = [...this.filteredUsers];
      list.sort((a, b) => {
        // peerCount is a number — sorting it as a string would put 10 before 2.
        if (key === "peerCount") return dir * ((a.peerCount || 0) - (b.peerCount || 0));
        const av = key === "name" ? (a.displayName || a.name || "") : (a[key] || "");
        const bv = key === "name" ? (b.displayName || b.name || "") : (b[key] || "");
        return dir * String(av).localeCompare(String(bv), undefined, { numeric: true });
      });
      return list;
    },
  },
  watch: {
    passwordUser(now, before) { this.dialogFocus(this._passwordA11y, now, before); },
    restoreUser(now, before) { this.dialogFocus(this._restoreA11y, now, before); },
    validUntilUser(now, before) { this.dialogFocus(this._validUntilA11y, now, before); },
  },
  async mounted() {
    this._passwordA11y = useModalA11y(this, "passwordPanel");
    this._restoreA11y = useModalA11y(this, "restorePanel");
    this._validUntilA11y = useModalA11y(this, "validUntilPanel");
    await this.load();
    this._offEscape = onEscape(() => {
      if (this.passwordUser) this.closePasswordDialog();
      else if (this.restoreUser) this.closeRestoreDialog();
      else if (this.validUntilUser) this.closeValidUntilDialog();
      else if (this.gwsOpen) this.closeGwsDialog();
    });
    this._offSlash = onSlashFocus(() => this.$refs.searchInput);
  },
  beforeUnmount() {
    if (this._offEscape) this._offEscape();
    if (this._offSlash) this._offSlash();
  },
  methods: {
    t(key, vars) { return t(key, vars); },

    dialogFocus(a11y, now, before) {
      if (now && !before) a11y?.onOpen();
      else if (!now && before) a11y?.onClose();
    },

    menuFor(u) {
      return [
        { items: [
          { key: "view", label: t("users.menu_view"), icon: "external-link",
            to: { name: "my-access", query: { as: u.id, asName: u.displayName } } },
          { key: "admin", label: u.isAdmin ? t("users.btn_revoke_admin") : t("users.btn_make_admin"),
            icon: u.isAdmin ? "shield-off" : "shield" },
          { key: "password", label: u.hasLocalPassword ? t("users.password_change") : t("users.password_set"),
            icon: "key" },
        ] },
        { label: t("users.menu_offboarding"), items: [
          { key: "enabled", label: u.enabled ? t("users.btn_disable") : t("users.btn_enable"),
            icon: u.enabled ? "pause-circle" : "play-circle" },
          { key: "valid-until", label: t("users.btn_valid_until"), icon: "clock" },
        ] },
        { items: [{ key: "delete", label: t("users.btn_delete"), icon: "trash", danger: true }] },
      ];
    },
    runAction(key, u) {
      return {
        admin: this.toggleAdmin, password: this.openPasswordDialog, enabled: this.toggleEnabled,
        "valid-until": this.startValidUntilEdit, delete: this.deleteUser,
      }[key](u);
    },

    usersSortBy(key) {
      if (this.usersSortKey === key) this.usersSortDir *= -1;
      else { this.usersSortKey = key; this.usersSortDir = 1; }
    },
    usersSortIcon(key) {
      if (this.usersSortKey !== key) return "↕";
      return this.usersSortDir === 1 ? "↑" : "↓";
    },

    // The edit modal can move a peer to a different user, and this view groups
    // its rows by user — without the reload the peer would still show under the
    // old owner until the next manual refresh.
    onPeerUpdated() {
      this.load();
    },

    async load() {
      this.loading = true;
      this.error = null;
      try {
        const res = await fetch("/api/v1/users");
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.users = await res.json();
      } catch (e) {
        this.error = t("users.error_load", { error: e.message });
      } finally {
        this.loading = false;
      }
    },

    async createUser() {
      if (!this.newUser.name || !this.newUser.email) return;
      this.submitting = true;
      this.error = null;
      try {
        const res = await fetch("/api/v1/users", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify(this.newUser),
        });
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.newUser = { name: "", email: "" };
        await this.load();
      } catch (e) {
        this.error = t("users.error_create", { error: e.message });
      } finally {
        this.submitting = false;
      }
    },

    async deleteUser(user) {
      const devices = user.peerCount === 0 ? ""
        : " " + t(user.peerCount === 1 ? "users.confirm_delete_devices_one" : "users.confirm_delete_devices_many",
          { n: user.peerCount });
      const ok = await confirmDialog(t("users.confirm_delete", { name: user.displayName }) + devices,
        { title: t("users.confirm_delete_title"), confirmLabel: t("users.btn_delete") });
      if (!ok) return;
      try {
        const res = await fetch("/api/v1/users/" + user.id, { method: "DELETE" });
        if (!res.ok) throw new Error("HTTP " + res.status);
        await this.load();
      } catch (e) {
        this.error = t("users.error_delete", { error: e.message });
      }
    },

    /** The user's devices, or null when they cannot be read right now. */
    async devicesOf(user) {
      try {
        const res = await fetch("/api/v1/users/" + user.id + "/peers");
        return res.ok ? await res.json() : null;
      } catch (e) {
        return null;
      }
    },

    async disableUser(user) {
      const devices = await this.devicesOf(user);
      const n = devices ? devices.filter((p) => p.enabled).length : null;
      const which = n === null ? "unknown" : n === 0 ? "none" : n === 1 ? "one" : "many";
      const ok = await confirmDialog(
        t("users.confirm_disable", { name: user.displayName }) + " " + t("users.confirm_disable_devices_" + which, { n }),
        { title: t("users.confirm_disable_title"), confirmLabel: t("users.btn_disable") });
      if (ok) await this.putEnabled(user, false, []);
    },

    async toggleEnabled(user) {
      if (user.enabled) return this.disableUser(user);
      // Switching a user back on does not switch their devices on: some were off before the
      // lock. When there are switched-off devices the admin chooses; otherwise nothing to ask,
      // and when the devices cannot be read, the user alone is enabled.
      const off = (await this.devicesOf(user) || []).filter((p) => !p.enabled);
      if (off.length === 0) return this.putEnabled(user, true, []);
      this.restoreUser = user;
      this.restorePeers = off;
      this.restoreSelected = new Set(off.map((p) => p.id));
    },

    toggleRestorePeer(id) {
      const next = new Set(this.restoreSelected);
      if (next.has(id)) next.delete(id); else next.add(id);
      this.restoreSelected = next;
    },

    closeRestoreDialog() {
      this.restoreUser = null;
      this.restorePeers = [];
      this.restoreSelected = new Set();
    },

    async confirmRestore(withPeers) {
      const user = this.restoreUser;
      if (!user) return;
      this.restoreSaving = true;
      try {
        await this.putEnabled(user, true, withPeers ? [...this.restoreSelected] : []);
      } finally {
        this.restoreSaving = false;
        this.closeRestoreDialog();
      }
    },

    async putEnabled(user, enabled, restorePeerIds) {
      try {
        const res = await fetch("/api/v1/users/" + user.id + "/enabled", {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ enabled, restorePeerIds }),
        });
        if (!res.ok) throw new Error("HTTP " + res.status);
        await this.load();
      } catch (e) {
        this.error = t("users.error_toggle", { error: e.message });
      }
    },

    async toggleAdmin(user) {
      const next = !user.isAdmin;
      const verb = next
        ? t("users.confirm_admin_grant", { name: user.displayName })
        : t("users.confirm_admin_revoke", { name: user.displayName });
      if (!await confirmDialog(verb)) return;
      try {
        const res = await fetch("/api/v1/users/" + user.id + "/admin", {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ isAdmin: next }),
        });
        if (!res.ok) throw new Error("HTTP " + res.status);
        await this.load();
      } catch (e) {
        this.error = t("users.error_role", { error: e.message });
      }
    },

    // oidc-unlink: since a login never re-points an account that is already
    // linked, this is how an admin lets one be linked afresh — after a switch
    // of identity provider, or when the provider re-created the user.
    async unlinkOidc(user) {
      const ok = await confirmDialog(t("users.confirm_unlink_oidc",
        { name: user.displayName, provider: user.oidcProviderLabel || user.oidcProvider }));
      if (!ok) return;
      try {
        const res = await fetch("/api/v1/users/" + user.id + "/oidc-link", { method: "DELETE" });
        if (!res.ok) throw new Error("HTTP " + res.status);
        await this.load();
      } catch (e) {
        this.error = t("users.error_unlink_oidc", { error: e.message });
      }
    },

    startNicknameEdit(u) {
      this.editingNicknameId = u.id;
      this.nicknameInput = u.nickname || "";
    },
    cancelNicknameEdit() {
      this.editingNicknameId = null;
      this.nicknameInput = "";
    },
    async saveNickname(userId) {
      try {
        const res = await fetch("/api/v1/users/" + userId + "/nickname", {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ nickname: this.nicknameInput }),
        });
        if (!res.ok) throw new Error("HTTP " + res.status);
        await this.load();
        this.cancelNicknameEdit();
      } catch (e) {
        this.error = t("users.error_nickname", { error: e.message });
      }
    },

    // Only for local (non-SSO) accounts — an SSO-linked user's name is
    // re-synced from the IdP on every login, so a direct edit here wouldn't
    // stick; those use the nickname override above instead.
    startNameEdit(u) {
      this.editingNameId = u.id;
      this.nameInput = u.name || "";
    },
    cancelNameEdit() {
      this.editingNameId = null;
      this.nameInput = "";
    },
    async saveName(userId) {
      const u = this.users.find((x) => x.id === userId);
      try {
        const res = await fetch("/api/v1/users/" + userId, {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ name: this.nameInput, email: u ? u.email : "" }),
        });
        if (!res.ok) {
          const b = await res.text();
          throw new Error("HTTP " + res.status + (b ? " — " + b.slice(0, 120) : ""));
        }
        await this.load();
        this.cancelNameEdit();
      } catch (e) {
        this.error = t("users.error_name", { error: e.message });
      }
    },

    startEmailEdit(u) {
      this.editingEmailId = u.id;
      this.emailInput = u.email || "";
    },
    cancelEmailEdit() {
      this.editingEmailId = null;
      this.emailInput = "";
    },
    async saveEmail(userId) {
      // The update endpoint takes the identity pair; keep the name unchanged.
      const u = this.users.find((x) => x.id === userId);
      try {
        const res = await fetch("/api/v1/users/" + userId, {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ name: u ? u.name : "", email: this.emailInput }),
        });
        if (!res.ok) {
          const b = await res.text();
          throw new Error("HTTP " + res.status + (b ? " — " + b.slice(0, 120) : ""));
        }
        await this.load();
        this.cancelEmailEdit();
      } catch (e) {
        this.error = t("users.error_email", { error: e.message });
      }
    },

    /**
     * Access deadline (#53). Same treatment the peer-level expiry already has
     * in peerModal.js — a native date field plus the consequences underneath —
     * because they are one concept at two scopes and should not look like two.
     */
    startValidUntilEdit(u) {
      this.validUntilUser = u;
      this.validUntilInput = u.validUntil ? u.validUntil.slice(0, 10) : "";
    },
    closeValidUntilDialog() {
      this.validUntilUser = null;
      this.validUntilInput = "";
    },
    async saveValidUntil() {
      const u = this.validUntilUser;
      if (!u) return;
      const day = this.validUntilInput;
      // A cleared field is the documented way to say "no expiry", so an empty
      // value is a real choice here, not a missing one.
      let payload = { validUntil: null };
      if (day) {
        // End of the chosen day in the browser's own zone, so "valid until the
        // 31st" means through the 31st rather than expiring at midnight as it
        // starts.
        payload = { validUntil: new Date(day + "T23:59:59").toISOString() };
      }

      this.validUntilSaving = true;
      try {
        const res = await fetch("/api/v1/users/" + u.id + "/valid-until", {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify(payload),
        });
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.closeValidUntilDialog();
        await this.load();
      } catch (e) {
        this.error = t("users.valid_until_error", { error: e.message });
      } finally {
        this.validUntilSaving = false;
      }
    },

    openPasswordDialog(u) {
      this.passwordInput = "";
      this.passwordShown = false;
      this.passwordError = null;
      this.passwordUser = u;
    },
    closePasswordDialog() {
      this.passwordUser = null;
      this.passwordInput = "";
    },
    async removePassword() {
      const u = this.passwordUser;
      this.closePasswordDialog(); // one dialog at a time: Escape in the question must not close two
      const ok = await confirmDialog(t("users.confirm_password_remove", { name: u.displayName }),
        { title: t("users.password_remove"), confirmLabel: t("users.password_remove") });
      if (!ok) return;
      try {
        await this.putPassword(u, "");
      } catch (e) {
        this.error = t("users.error_password", { error: e.message });
      }
    },
    async savePassword() {
      this.passwordSaving = true;
      this.passwordError = null;
      try {
        await this.putPassword(this.passwordUser, this.passwordInput);
        this.closePasswordDialog();
      } catch (e) {
        this.passwordError = t("users.error_password", { error: e.message });
      } finally {
        this.passwordSaving = false;
      }
    },
    async putPassword(user, password) {
      this.error = null;
      this.info = null;
      const res = await fetch("/api/v1/users/" + user.id + "/password", {
        method: "PUT",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ password }),
      });
      if (!res.ok) {
        const b = await res.text();
        throw new Error("HTTP " + res.status + (b ? " — " + b.slice(0, 120) : ""));
      }
      const result = await res.json();
      // session-revoke-on-password-change: a password change ends every
      // other session of that account — invisible unless we say so, and
      // an admin who doesn't realize they just signed someone out calls
      // support.
      if (result.sessionsRevoked > 0) {
        this.info = t("users.password_sessions_revoked", { count: result.sessionsRevoked });
      }
      await this.load();
    },

    relativeTime(iso) { return relativeTime(iso); },
    formatDate(iso) { return formatDate(iso); },
    formatDay(iso) { return formatDay(iso); },

    async openGwsDialog() {
      this.gwsOpen = true;
      this.gwsResult = null;
      this.gwsError = null;
      this.gwsSelected = new Set();
      await this.loadGwsPreview();
    },
    closeGwsDialog() {
      this.gwsOpen = false;
      this.gwsUsers = [];
      this.gwsResult = null;
      this.gwsError = null;
    },
    async loadGwsPreview() {
      this.gwsLoading = true;
      this.gwsError = null;
      try {
        const res = await fetch("/api/v1/users/import/google");
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || "HTTP " + res.status);
        this.gwsConfigured = data.configured;
        this.gwsUsers = data.users || [];
      } catch (e) {
        this.gwsError = t("users.gws_error", { error: e.message });
      } finally {
        this.gwsLoading = false;
      }
    },
    toggleGwsUser(email) {
      if (this.gwsSelected.has(email)) {
        this.gwsSelected.delete(email);
      } else {
        this.gwsSelected.add(email);
      }
      // Trigger reactivity — Vue 3 doesn't observe Set mutations automatically
      this.gwsSelected = new Set(this.gwsSelected);
    },
    selectAllNew() {
      const newEmails = this.gwsUsers.filter(u => u.status === "new").map(u => u.email);
      this.gwsSelected = new Set(newEmails);
    },
    async importGwsSelected() {
      // No empty-selection guard here: the only button that calls this is
      // already :disabled="... || gwsSelected.size === 0", so this can't
      // actually be reached with nothing selected.
      this.gwsImporting = true;
      this.gwsError = null;
      try {
        const res = await fetch("/api/v1/users/import/google", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ emails: [...this.gwsSelected] }),
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || "HTTP " + res.status);
        this.gwsResult = data;
        this.gwsSelected = new Set();
        await Promise.all([this.load(), this.loadGwsPreview()]);
      } catch (e) {
        this.gwsError = t("users.gws_error", { error: e.message });
      } finally {
        this.gwsImporting = false;
      }
    },
  },
  template: `
    <div class="page-header">
      <h1>{{ t('users.title') }}
        <span v-if="users.length" class="muted" style="font-family: var(--font-mono); font-size: var(--text-md); margin-left: var(--space-3)">
          {{ filteredUsers.length }}<template v-if="quickFilter.trim()"> / {{ users.length }}</template>
        </span>
      </h1>
      <div style="display: flex; gap: var(--space-2)">
        <input ref="searchInput" class="input input-sm" type="search" v-model="quickFilter"
               :placeholder="t('users.quickfilter_ph')" style="width: 220px" />
        <button v-if="googleWsAvailable" class="btn btn-ghost btn-sm" @click="openGwsDialog">
          <Icon name="users" :size="13" />{{ t('users.gws_btn') }}
        </button>
      </div>
    </div>

    <div v-if="passwordUser" class="modal-backdrop" @click.self="closePasswordDialog">
      <div ref="passwordPanel" class="modal modal-sm" role="dialog" aria-modal="true" aria-labelledby="passwordDialogTitle">
        <div class="modal-header">
          <h2 id="passwordDialogTitle">{{ t('users.password_title', { name: passwordUser.displayName }) }}</h2>
        </div>
        <form @submit.prevent="savePassword">
          <div class="modal-body">
            <div v-if="passwordError" class="error-banner">{{ passwordError }}</div>
            <div class="field" style="margin-bottom: 0">
              <label for="passwordInput">{{ t('users.password_new') }}</label>
              <div class="input-reveal">
                <input id="passwordInput" class="input" :type="passwordShown ? 'text' : 'password'" v-model="passwordInput"
                       autocomplete="new-password" minlength="8" required aria-describedby="passwordHint" />
                <button type="button" class="input-reveal-btn" @click="passwordShown = !passwordShown"
                        :aria-label="passwordShown ? t('common.pw_hide') : t('common.pw_show')"
                        :title="passwordShown ? t('common.pw_hide') : t('common.pw_show')">
                  <Icon :name="passwordShown ? 'eye-off' : 'eye'" :size="16" />
                </button>
              </div>
              <div id="passwordHint" class="field-hint">{{ t('users.password_hint') }}</div>
            </div>
          </div>
          <div class="modal-footer">
            <button v-if="passwordUser.hasLocalPassword" type="button" class="btn btn-ghost modal-footer-left"
                    :disabled="passwordSaving" @click="removePassword">{{ t('users.password_remove') }}</button>
            <button type="button" class="btn btn-ghost" @click="closePasswordDialog">{{ t('common.cancel') }}</button>
            <button type="submit" class="btn btn-primary" :disabled="passwordSaving || passwordInput.length < 8">
              {{ t('common.save') }}
            </button>
          </div>
        </form>
      </div>
    </div>

    <!-- user-enable-restores-peers: choose which switched-off devices come back with the user -->
    <div v-if="restoreUser" class="modal-backdrop" @click.self="closeRestoreDialog">
      <div ref="restorePanel" class="modal modal-sm" role="dialog" aria-modal="true" aria-labelledby="restoreDialogTitle">
        <div class="modal-header">
          <h2 id="restoreDialogTitle">{{ t('users.restore_title', { name: restoreUser.displayName }) }}</h2>
          <button class="btn btn-ghost btn-sm" @click="closeRestoreDialog">✕</button>
        </div>
        <div class="modal-body">
          <p style="margin-top: 0">{{ t('users.restore_intro') }}</p>
          <label v-for="p in restorePeers" :key="p.id"
                 style="display: flex; align-items: center; gap: var(--space-3); padding: var(--space-2) 0">
            <input type="checkbox" :checked="restoreSelected.has(p.id)" @change="toggleRestorePeer(p.id)" />
            <span>{{ p.name }}</span>
            <span class="mono muted" style="font-size: var(--text-xs)">{{ p.assignedIp || p.assignedIpv6 }}</span>
            <span class="muted" style="margin-left: auto; font-size: var(--text-xs)">
              {{ p.lastSeenAt ? t('users.restore_last_seen', { when: relativeTime(p.lastSeenAt) }) : t('users.restore_never_seen') }}
            </span>
          </label>
        </div>
        <div class="modal-footer">
          <button type="button" class="btn btn-ghost" :disabled="restoreSaving" @click="confirmRestore(false)">
            {{ t('users.restore_user_only') }}
          </button>
          <button type="button" class="btn btn-primary" :disabled="restoreSaving || restoreSelected.size === 0"
                  @click="confirmRestore(true)">
            {{ t('users.restore_with_peers', { n: restoreSelected.size }) }}
          </button>
        </div>
      </div>
    </div>

    <!-- Google Workspace Import Dialog -->
    <!-- Access deadline (#53) — same shape as the peer-level expiry in peerModal.js. -->
    <div v-if="validUntilUser" class="modal-backdrop" @click.self="closeValidUntilDialog">
      <div ref="validUntilPanel" class="modal modal-sm" role="dialog" aria-modal="true" aria-labelledby="validUntilDialogTitle">
        <div class="modal-header">
          <h2 id="validUntilDialogTitle">{{ t('users.valid_until_title', { name: validUntilUser.displayName }) }}</h2>
          <button class="btn btn-ghost btn-sm" @click="closeValidUntilDialog">✕</button>
        </div>
        <div class="modal-body">
          <div class="field">
            <label for="validUntilInput">{{ t('users.valid_until_label') }}</label>
            <input id="validUntilInput" type="date" class="input mono" v-model="validUntilInput"
                   style="width: 200px" @keyup.enter="saveValidUntil" />
            <div class="field-hint">{{ t('users.valid_until_empty_hint') }}</div>
          </div>
          <div class="callout callout-warning" style="margin-top: var(--space-4); margin-bottom: 0">
            <span>{{ t('users.valid_until_consequences') }}</span>
          </div>
        </div>
        <div class="modal-footer">
          <button type="button" class="btn btn-ghost" @click="closeValidUntilDialog">{{ t('common.cancel') }}</button>
          <button type="button" class="btn btn-primary" :disabled="validUntilSaving" @click="saveValidUntil">
            {{ t('common.save') }}
          </button>
        </div>
      </div>
    </div>

    <div v-if="gwsOpen" style="position: fixed; inset: 0; background: rgba(0,0,0,.45); z-index: 200; display: flex; align-items: center; justify-content: center; padding: var(--space-4)">
      <div class="card" style="width: 100%; max-width: 680px; max-height: 80vh; display: flex; flex-direction: column; overflow: hidden">
        <div style="display: flex; align-items: center; justify-content: space-between; padding: var(--space-4) var(--space-5); border-bottom: 1px solid var(--border)">
          <h2 style="margin: 0; font-size: var(--text-md)">{{ t('users.gws_title') }}</h2>
          <button class="btn btn-ghost btn-sm" @click="closeGwsDialog">✕</button>
        </div>

        <div style="flex: 1; overflow-y: auto; padding: var(--space-4) var(--space-5)">
          <div v-if="gwsLoading" class="muted">{{ t('users.gws_loading') }}</div>
          <div v-else-if="gwsError" class="error-banner">{{ gwsError }}</div>
          <div v-else-if="!gwsConfigured" class="callout callout-warning">{{ t('users.gws_not_configured') }}</div>
          <div v-else-if="gwsUsers.length === 0" class="muted">{{ t('users.gws_empty') }}</div>
          <template v-else>
            <div v-if="gwsResult" style="margin-bottom: var(--space-3); color: var(--success-fg); font-size: var(--text-sm)">
              {{ t('users.gws_result', { imported: gwsResult.imported, skipped: gwsResult.skipped }) }}
              <span v-if="gwsResult.errors && gwsResult.errors.length" style="color: var(--warning-fg)">
                {{ t('users.gws_result_errors', { n: gwsResult.errors.length }) }}
              </span>
            </div>
            <div style="margin-bottom: var(--space-3)">
              <button class="btn btn-ghost btn-sm" @click="selectAllNew">{{ t('users.gws_select_all_new') }}</button>
            </div>
            <table class="table">
              <thead>
                <tr>
                  <th style="width: 32px"></th>
                  <th>{{ t('users.gws_th_name') }}</th>
                  <th>{{ t('users.gws_th_email') }}</th>
                  <th>{{ t('users.gws_th_status') }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="u in gwsUsers" :key="u.email"
                    :style="u.status !== 'new' ? 'opacity: 0.5' : ''"
                    @click="u.status === 'new' && toggleGwsUser(u.email)"
                    style="cursor: pointer">
                  <td>
                    <input type="checkbox"
                           :checked="gwsSelected.has(u.email)"
                           :disabled="u.status !== 'new'"
                           @change.stop="toggleGwsUser(u.email)"
                           @click.stop />
                  </td>
                  <td>{{ u.name || '—' }}</td>
                  <td class="mono">{{ u.email }}</td>
                  <td>
                    <span :class="['badge', u.status === 'new' ? 'badge-success' : u.status === 'suspended' ? 'badge-neutral' : 'badge-info']">
                      {{ t('users.gws_status_' + u.status) }}
                    </span>
                  </td>
                </tr>
              </tbody>
            </table>
          </template>
        </div>

        <div style="display: flex; gap: var(--space-3); padding: var(--space-4) var(--space-5); border-top: 1px solid var(--border); justify-content: flex-end">
          <button class="btn btn-ghost btn-sm" @click="closeGwsDialog">{{ t('users.gws_btn_close') }}</button>
          <button v-if="gwsConfigured && gwsUsers.length > 0"
                  class="btn btn-primary btn-sm"
                  :disabled="gwsImporting || gwsSelected.size === 0"
                  @click="importGwsSelected">
            {{ gwsImporting ? t('users.gws_importing') : t('users.gws_btn_import') }}
            <span v-if="gwsSelected.size > 0" class="mono" style="margin-left: 4px">({{ gwsSelected.size }})</span>
          </button>
        </div>
      </div>
    </div>

    <div v-if="error" class="error-banner">{{ error }}</div>
    <div v-if="info" class="callout callout-info" style="margin-bottom: var(--space-4)"><div>{{ info }}</div></div>

    <!-- Only for the first load: after an action in a row the table stays, and with it the
         scroll position and the keyboard focus. -->
    <div v-if="loading && users.length === 0" style="display: flex; flex-direction: column; gap: var(--space-3)">
      <div v-for="i in 5" :key="i" style="display: flex; gap: var(--space-4); align-items: center">
        <div class="skeleton" style="width: 32px; height: 32px; border-radius: var(--radius-full)"></div>
        <div class="skeleton" style="flex: 2; height: 14px"></div>
        <div class="skeleton" style="flex: 1; height: 14px"></div>
        <div class="skeleton" style="width: 48px; height: 14px"></div>
        <div class="skeleton" style="flex: 1; height: 14px"></div>
      </div>
    </div>

    <div v-else-if="users.length === 0" class="empty-state">
      <h2>{{ t('users.empty_title') }}</h2>
      <p>{{ t('users.empty_desc') }}</p>
    </div>

    <div v-else-if="filteredUsers.length === 0" class="muted" style="padding: var(--space-4) 0">
      {{ t('users.empty_filtered', { query: quickFilter.trim() }) }}
    </div>

    <div v-else class="table-wide">
    <table class="table">
      <thead>
        <tr>
          <th @click="usersSortBy('name')" style="cursor: pointer; user-select: none; white-space: nowrap">
            {{ t('users.th_name') }} <span class="muted" style="font-size: 10px">{{ usersSortIcon('name') }}</span>
          </th>
          <th @click="usersSortBy('email')" style="cursor: pointer; user-select: none; white-space: nowrap">
            {{ t('users.th_email') }} <span class="muted" style="font-size: 10px">{{ usersSortIcon('email') }}</span>
          </th>
          <th>{{ t('users.th_identity') }}</th>
          <th>{{ t('users.th_role') }}</th>
          <th>{{ t('users.th_status') }}</th>
          <th @click="usersSortBy('peerCount')" style="cursor: pointer; user-select: none; white-space: nowrap">
            {{ t('users.th_peers') }} <span class="muted" style="font-size: 10px">{{ usersSortIcon('peerCount') }}</span>
          </th>
          <th>{{ t('users.th_created') }}</th>
          <th class="table-actions"></th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="u in sortedFilteredUsers" :key="u.id" :style="!u.enabled ? 'opacity: 0.55' : ''">
          <td>
            <span style="display: inline-flex; align-items: center; gap: var(--space-2)">
              <Avatar :user="u" :size="32" editable @error="error = $event" />
              <!-- Local accounts: the name itself is directly, durably editable —
                   nothing re-syncs it, so a plain rename is the honest control. -->
              <template v-if="!u.ssoLinked">
                <span v-if="editingNameId !== u.id" style="display: inline-flex; align-items: center; gap: var(--space-1); flex-wrap: nowrap">
                  <span>{{ u.name }}</span>
                  <button @click="startNameEdit(u)" class="btn btn-ghost btn-sm" style="padding: 2px 6px; flex-shrink: 0" :title="t('users.btn_rename')">
                    <Icon name="edit" :size="12" />
                  </button>
                </span>
                <span v-else style="display: inline-flex; align-items: center; gap: var(--space-2)">
                  <input class="input" style="width: 160px; height: 28px; font-size: var(--text-sm); padding: 0 8px"
                         v-model="nameInput"
                         @keyup.enter="saveName(u.id)"
                         @keyup.escape="cancelNameEdit"
                         autofocus />
                  <button @click="saveName(u.id)" class="btn btn-primary btn-sm" style="height: 28px">✓</button>
                  <button @click="cancelNameEdit" class="btn btn-ghost btn-sm" style="height: 28px">✕</button>
                </span>
              </template>
              <!-- SSO-linked accounts: "name" is overwritten from the IdP's
                   claim on every login, so it isn't durably editable — the
                   nickname is a local override that survives that resync,
                   shown alongside the IdP's own name in parens. -->
              <template v-else>
                <span v-if="editingNicknameId !== u.id" style="display: inline-flex; align-items: center; gap: var(--space-1); flex-wrap: nowrap">
                  <span>{{ u.displayName }}</span>
                  <span v-if="u.nickname" class="muted mono" style="font-size: var(--text-xs)">({{ u.name }})</span>
                  <button @click="startNicknameEdit(u)" class="btn btn-ghost btn-sm" style="padding: 2px 6px; flex-shrink: 0" :title="t('users.btn_nickname')">
                    <Icon name="edit" :size="12" />
                  </button>
                </span>
                <span v-else style="display: inline-flex; align-items: center; gap: var(--space-2)">
                  <input class="input" style="width: 140px; height: 28px; font-size: var(--text-sm); padding: 0 8px"
                         v-model="nicknameInput"
                         :placeholder="u.name"
                         @keyup.enter="saveNickname(u.id)"
                         @keyup.escape="cancelNicknameEdit"
                         autofocus />
                  <button @click="saveNickname(u.id)" class="btn btn-primary btn-sm" style="height: 28px">✓</button>
                  <button @click="cancelNicknameEdit" class="btn btn-ghost btn-sm" style="height: 28px">✕</button>
                </span>
              </template>
            </span>
          </td>
          <td class="mono">
            <span v-if="editingEmailId !== u.id" style="display: inline-flex; align-items: center; gap: var(--space-1)">
              <span>{{ u.email }}</span>
              <button @click="startEmailEdit(u)" class="btn btn-ghost btn-sm" style="padding: 2px 6px; flex-shrink: 0" :title="t('users.btn_email')">
                <Icon name="edit" :size="12" />
              </button>
            </span>
            <span v-else style="display: inline-flex; align-items: center; gap: var(--space-2)">
              <input class="input" type="email" style="width: 190px; height: 28px; font-size: var(--text-sm); padding: 0 8px"
                     v-model="emailInput"
                     @keyup.enter="saveEmail(u.id)"
                     @keyup.escape="cancelEmailEdit"
                     autofocus />
              <button @click="saveEmail(u.id)" class="btn btn-primary btn-sm" style="height: 28px">✓</button>
              <button @click="cancelEmailEdit" class="btn btn-ghost btn-sm" style="height: 28px">✕</button>
            </span>
          </td>
          <td>
            <!-- users-identity-pill: how this user can log in, not just
                 whether — a user can hold both at once (password set, then
                 also linked to an IdP, or vice versa), so both pills show. -->
            <span style="display: inline-flex; gap: var(--space-1); flex-wrap: wrap">
              <span v-if="u.hasLocalPassword" class="badge badge-neutral">
                <Icon name="key" :size="12" />{{ t('users.identity_local') }}
              </span>
              <span v-if="u.oidcProvider" class="badge badge-neutral">
                <span v-if="u.oidcProvider === 'microsoft'" class="oauth-mark oauth-mark--ms"
                      style="width: 12px; height: 12px" aria-hidden="true">
                  <span></span><span></span><span></span><span></span>
                </span>
                <span v-else-if="u.oidcProvider === 'google'" class="oauth-mark oauth-mark--google"
                      style="width: 12px; height: 12px; font-size: 9px" aria-hidden="true">G</span>
                <Icon v-else name="identity" :size="12" />
                {{ u.oidcProviderLabel }}
                <!-- On the pill that shows the link, so releasing it sits where
                     the link is read. A real button, reachable by touch. -->
                <button type="button" class="btn btn-ghost btn-sm" @click="unlinkOidc(u)"
                        style="padding: 0 2px; height: auto; min-height: 0; margin-left: 2px"
                        :title="t('users.btn_unlink_oidc')" :aria-label="t('users.btn_unlink_oidc')">
                  <Icon name="unlink" :size="11" />
                </button>
              </span>
              <span v-if="!u.hasLocalPassword && !u.oidcProvider" class="muted" style="font-size: var(--text-xs)">—</span>
            </span>
          </td>
          <td>
            <span :class="['badge', u.isAdmin ? 'badge-info' : 'badge-neutral']">
              {{ u.isAdmin ? t('users.role_admin') : t('users.role_user') }}
            </span>
          </td>
          <td>
            <!-- Expiry is shown ahead of enabled: a user can be "enabled" and
                 still have no access because their window closed (#53), and
                 the badge must not claim otherwise. -->
            <span v-if="u.accessExpired" class="badge badge-warning" :title="formatDay(u.validUntil)">
              <Icon name="clock" :size="12" />{{ t('users.status_expired') }}
            </span>
            <span v-else :class="['badge', u.enabled ? 'badge-success' : 'badge-neutral']">
              {{ u.enabled ? t('users.status_active') : t('users.status_disabled') }}
            </span>
            <div v-if="u.validUntil && !u.accessExpired" class="muted" style="font-size: var(--text-xs); margin-top: 2px">
              {{ t('users.valid_until_hint', { date: formatDay(u.validUntil) }) }}
            </div>
          </td>
          <td>
            <button class="btn btn-ghost btn-sm" @click="$router.push({ name: 'peers', query: { user: u.id } })" style="font-family: var(--font-mono); padding: 2px 8px">
              <Icon name="peers" :size="13" />{{ u.peerCount }}
            </button>
          </td>
          <td class="muted" :title="formatDate(u.createdAt)">{{ relativeTime(u.createdAt) }}</td>
          <td class="table-actions">
            <button class="btn btn-secondary btn-sm" @click="openCreatePeer(u.id)">{{ t('users.btn_add_peer') }}</button>
            <ActionMenu :label="t('users.more_actions', { name: u.displayName })" :groups="menuFor(u)"
                        style="margin-left: var(--space-1)" @select="(key) => runAction(key, u)" />
          </td>
        </tr>
      </tbody>
    </table>
    </div>

    <div class="page-header" style="margin-top: var(--space-8)">
      <h2 style="font-size: var(--text-lg); font-weight: 600; margin: 0">{{ t('users.create_title') }}</h2>
    </div>
    <form
      class="card card-pad"
      style="max-width: 480px"
      @submit.prevent="createUser"
    >
      <div class="field">
        <label for="name">{{ t('users.field_name') }}</label>
        <input id="name" class="input" v-model="newUser.name" required :placeholder="t('users.field_name_ph')" />
      </div>
      <div class="field" style="margin-bottom: var(--space-5)">
        <label for="newEmail">{{ t('users.field_email') }}</label>
        <input
          id="newEmail"
          class="input"
          type="email"
          v-model="newUser.email"
          required
          :placeholder="t('users.field_email_ph')"
        />
      </div>
      <button type="submit" class="btn btn-primary" :disabled="submitting">
        {{ submitting ? t('users.btn_creating') : t('users.btn_create') }}
      </button>
    </form>

    ${peerModalTemplate}
  `,
});
