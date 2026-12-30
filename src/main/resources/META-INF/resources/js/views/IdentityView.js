import { defineComponent } from "vue";
import { t, locale, relativeTime } from "/js/i18n.js";
import { onEscape } from "/js/keyboard.js";
import { Icon } from "/js/Icons.js";
import { confirmDialog } from "/js/confirmDialog.js";
import { EntraCertificatePanel } from "/js/entraCertificate.js";
import { isConfigured, secretStatusKey } from "/js/identityStatus.js";

// Identity-Seite mit Hierarchie: aktiver Provider als Hero oben, alle anderen
// als kompakte "Strip"-Karten darunter. Genau einer kann aktiv sein — das wird
// vom Backend erzwungen (siehe OidcProviderService.deactivateOthers). Beim
// Wechsel zeigt das Frontend einen Confirm-Dialog, damit der Admin nicht
// versehentlich aussperrt.
//
// States:
//   - keiner aktiv, keiner konfiguriert  → Empty-Hero "Wähle einen Provider"
//   - keiner aktiv, einer konfiguriert   → Empty-Hero + Strip "Entwurf vorhanden"
//   - einer aktiv                        → Provider-Hero + andere Strip darunter
// In allen States ist die ENV-Admin-Strip ganz unten als Sicherheitsanker.
// Reads whatever a failing response carries — a JSON {error}/{message}, or a
// plain-text body — and falls back to the status line. Quarkus answers a
// BadRequestException with its message as text, and for provider setup that
// message is the whole point of the response.
async function errorTextOf(res) {
  const raw = await res.text().catch(() => "");
  if (raw) {
    try {
      const j = JSON.parse(raw);
      const msg = j.error || j.message || j.detail;
      if (msg) return msg;
    } catch (_) {
      return raw.slice(0, 300);
    }
  }
  return "HTTP " + res.status;
}

export default defineComponent({
  name: "IdentityView",
  components: { Icon, EntraCertificatePanel },
  data() {
    return {
      lang: locale.current,
      loading: true,
      error: null,
      providers: [],
      editing: null,       // providerKey oder null
      draft: null,         // siehe draftFor()
      saving: false,
      pendingSwitch: null, // providerKey (fixed) oder custom-Provider-id, wenn Wechsel-Confirm offen ist
      // Generische OIDC-Provider (Okta/Auth0/Keycloak/beliebig, issue #69) —
      // eigene Liste + eigenes Edit-Panel, weil das Feld-Set (Issuer-URL/
      // Domain + Discovery) sich zu stark von MS365/Google unterscheidet, um
      // es ins bestehende draft/edit-Modell zu pressen. Nehmen aber an der
      // GLEICHEN Mutual-Exclusion teil wie die zwei festen Provider — daher
      // fließen sie in activeProviderUnified mit ein.
      customProviders: [],
      customEditing: null,  // custom-Provider-id, "new:<preset>" (preset|"custom"), oder null
      customDraft: null,
      customSaving: false,
      customError: null,
      customRediscovering: false,
      // Google Workspace SA config
      gwsForm: { serviceAccountJson: "", impersonationEmail: "" },
      gwsConfigured: false,
      // Whether the account-status sync can use it: service account and admin address. null = not loaded yet.
      gwsReady: null,
      gwsSaving: false,
      gwsSaved: false,
      gwsError: null,
      // Copy-Feedback für die Redirect-URI: der Button zeigt kurz ein Häkchen
      // bzw. einen Fehlerhinweis und fällt danach in den Normalzustand zurück.
      redirectCopied: false,
      redirectCopyFailed: false,
      // Entra configuration test (#81): checks each value separately so the
      // report can name the field at fault instead of leaving the first wrong
      // one to surface as a login error later.
      testing: false,
      syncSaving: false,
      syncRunning: false,
      syncError: null,
      syncIntervals: [5, 10, 15, 30, 60],
      testReport: null,
      testError: null,
      // Set from ?consent= after Microsoft sends the browser back from the
      // admin-consent flow — that return is not a login and used to be
      // reported as a CSRF failure.
      consentNotice: null,
    };
  },
  computed: {
    _lang() { return locale.current; },
    activeProvider() {
      return this.providers.find((p) => p.enabled) || null;
    },
    otherProviders() {
      return this.providers.filter((p) => !p.enabled);
    },
    // Google is asked with the service account of the directory import.
    syncLacksImport() {
      return !!this.activeProvider && this.activeProvider.providerKey === "google" && this.gwsReady === false;
    },
    editingProvider() {
      return this.providers.find((p) => p.providerKey === this.editing) || null;
    },
    // The one active custom provider, if the currently active OIDC provider
    // (mutual exclusion spans both tables, issue #69) happens to be a custom
    // one rather than MS365/Google.
    activeCustomProvider() {
      return this.customProviders.find((p) => p.enabled) || null;
    },
    otherCustomProviders() {
      return this.customProviders.filter((p) => !p.enabled);
    },
    // True once ANY provider (fixed or custom) is active — gates whether the
    // fixed-provider strips still offer "Aktivieren" vs. only "Verwenden"
    // (a swap), matching the existing single-active-provider invariant now
    // that a second provider *family* can hold that slot.
    anyProviderActive() {
      return !!this.activeProvider || !!this.activeCustomProvider;
    },
    editingCustomProvider() {
      return this.customProviders.find((p) => p.id === this.customEditing) || null;
    },
    // "new:<preset|custom>" while creating; the preset drives which fields
    // the add-form shows (domain-only for auth0/okta, full issuer URL for
    // the fully generic tile).
    customCreatingPreset() {
      if (!this.customEditing || !this.customEditing.startsWith("new:")) return null;
      return this.customEditing.slice(4);
    },
  },
  async mounted() {
    const consent = this.$route && this.$route.query ? this.$route.query.consent : null;
    if (consent === "granted" || consent === "declined") {
      this.consentNotice = { granted: consent === "granted", detail: this.$route.query.detail || null };
      // Drop the query so a reload does not resurrect the banner.
      this.$router.replace({ name: "identity" });
    }
    await Promise.all([this.load(), this.loadCustomProviders(), this.loadGwsSettings()]);
    this._offEscape = onEscape(() => { if (this.pendingSwitch) this.abortSwitch(); });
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
        const res = await fetch("/api/v1/identity/providers");
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.providers = await res.json();
      } catch (e) {
        this.error = t("identity.error_load", { error: e.message });
      } finally {
        this.loading = false;
      }
    },
    draftFor(p) {
      return {
        clientId: p.clientId || "",
        clientSecret: "",
        tenantId: p.tenantId || "",
        allowedDomains: p.allowedDomains || "",
      };
    },
    redirectUriFor(providerKey) {
      return window.location.origin + "/api/v1/auth/oidc/" + providerKey + "/callback";
    },
    async copyRedirectUri(text) {
      try {
        if (navigator.clipboard && window.isSecureContext) {
          await navigator.clipboard.writeText(text);
        } else {
          // navigator.clipboard needs a secure context (HTTPS/localhost) — a
          // hub reached over plain HTTP is exactly the case where an admin is
          // still setting up the provider, so fall back to execCommand rather
          // than silently doing nothing.
          const ta = document.createElement("textarea");
          ta.value = text;
          ta.style.position = "fixed";
          ta.style.opacity = "0";
          document.body.appendChild(ta);
          ta.focus();
          ta.select();
          const ok = document.execCommand("copy");
          document.body.removeChild(ta);
          if (!ok) throw new Error("execCommand copy failed");
        }
        this.redirectCopied = true;
        setTimeout(() => (this.redirectCopied = false), 2000);
      } catch (_) {
        this.redirectCopyFailed = true;
        setTimeout(() => (this.redirectCopyFailed = false), 2000);
      }
    },
    providerLabel(key) {
      return key === "microsoft" ? t("identity.ms") : t("identity.google");
    },
    providerSubtitle(p) {
      if (p.providerKey === "microsoft") {
        return p.tenantId ? "Tenant " + this.shortTenant(p.tenantId) : "Single-Tenant Entra ID";
      }
      return p.allowedDomains || "OAuth 2.0 Client";
    },
    shortTenant(tid) {
      if (!tid) return "—";
      return tid.length > 13 ? tid.slice(0, 8) + "…" + tid.slice(-4) : tid;
    },
    startEdit(providerKey) {
      const p = this.providers.find((x) => x.providerKey === providerKey);
      if (!p) return;
      this.cancelCustomEdit();
      this.editing = providerKey;
      this.draft = this.draftFor(p);
    },
    cancelEdit() {
      this.editing = null;
      this.draft = null;
    },

    // PUT mit dem aktuellen Draft; optional enabled flag mitsenden
    async putDraft(providerKey, enabledOverride) {
      const body = {
        clientId: this.draft.clientId,
        tenantId: this.draft.tenantId,
        allowedDomains: this.draft.allowedDomains,
      };
      if (this.draft.clientSecret && this.draft.clientSecret.length > 0) {
        body.clientSecret = this.draft.clientSecret;
      }
      if (typeof enabledOverride === "boolean") body.enabled = enabledOverride;

      const res = await fetch("/api/v1/identity/providers/" + providerKey, {
        method: "PUT",
        headers: { "content-type": "application/json" },
        body: JSON.stringify(body),
      });
      // The server's own sentence is the useful one here — it is what names
      // the Secret ID mistake (#81) — so it is preferred over the status line.
      if (!res.ok) throw new Error(await errorTextOf(res));
      return await res.json();
    },
    // Runs the Entra checks and shows which field is at fault (#81).
    async runConfigTest(providerKey) {
      this.testing = true;
      this.testError = null;
      this.testReport = null;
      try {
        const res = await fetch("/api/v1/identity/providers/" + providerKey + "/test", { method: "POST" });
        if (!res.ok) throw new Error(await errorTextOf(res));
        this.testReport = await res.json();
      } catch (e) {
        this.testError = t("identity.test_error", { error: e.message });
      } finally {
        this.testing = false;
      }
    },
    // Account-status sync (BR-056): saved on the spot, like a switch — the setting
    // changes what the hub does on a timer, so it should not wait behind a form's Save button.
    async setSync(patch) {
      this.syncSaving = true;
      this.syncError = null;
      try {
        const res = await fetch("/api/v1/identity/providers/" + this.activeProvider.providerKey, {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify(patch),
        });
        if (!res.ok) throw new Error(await errorTextOf(res));
        await this.load();
      } catch (e) {
        this.syncError = e.message;
      } finally {
        this.syncSaving = false;
      }
    },
    async runSyncNow() {
      this.syncRunning = true;
      this.syncError = null;
      try {
        const res = await fetch("/api/v1/identity/providers/" + this.activeProvider.providerKey + "/sync", { method: "POST" });
        if (!res.ok) throw new Error(await errorTextOf(res));
        await this.load();
      } catch (e) {
        this.syncError = e.message;
      } finally {
        this.syncRunning = false;
      }
    },
    syncStatusText(p) {
      if (!p.lastSyncAt) return t("identity.sync_never");
      const when = relativeTime(p.lastSyncAt);
      if (p.lastSyncStatus === "ok") return t("identity.sync_ok", { when, n: p.lastSyncDisabled });
      if (p.lastSyncStatus === "blocked") return t("identity.sync_blocked", { when, message: p.lastSyncMessage || "" });
      return t("identity.sync_failed", { when, message: p.lastSyncMessage || "" });
    },
    dismissTest() {
      this.testReport = null;
      this.testError = null;
    },
    testFieldLabel(field) {
      return t("identity.test_field_" + field) || field;
    },
    async saveDraft() {
      if (!this.editing) return;
      this.saving = true;
      this.error = null;
      try {
        await this.putDraft(this.editing);
        await this.load();
        this.cancelEdit();
      } catch (e) {
        this.error = t("identity.error_save", { error: e.message });
      } finally {
        this.saving = false;
      }
    },

    // Toggle eines konfigurierten Providers (ohne Draft im Edit-Modus)
    async setEnabled(providerKey, enabled) {
      this.error = null;
      try {
        const res = await fetch("/api/v1/identity/providers/" + providerKey, {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ enabled }),
        });
        if (!res.ok) {
          const err = await res.json().catch(() => ({}));
          throw new Error(err.error || ("HTTP " + res.status));
        }
        await this.load();
      } catch (e) {
        this.error = t("identity.error_toggle", { error: e.message });
      }
    },
    requestActivate(providerKey) {
      this.requestActivateAny("fixed", providerKey);
    },
    // Mutual exclusion now spans MS365/Google *and* every custom provider
    // (issue #69) — this is the one place that decides whether a swap needs
    // confirming, regardless of which family the currently-active and
    // newly-requested provider belong to.
    requestActivateAny(kind, key) {
      const current = this.activeProvider
          ? { kind: "fixed", key: this.activeProvider.providerKey }
          : this.activeCustomProvider
          ? { kind: "custom", key: this.activeCustomProvider.id }
          : null;
      if (current && (current.kind !== kind || current.key !== key)) {
        this.pendingSwitch = { kind, key };
        return;
      }
      this.setEnabledAny(kind, key, true);
    },
    setEnabledAny(kind, key, enabled) {
      return kind === "custom" ? this.setCustomEnabled(key, enabled) : this.setEnabled(key, enabled);
    },
    confirmSwitch() {
      const target = this.pendingSwitch;
      this.pendingSwitch = null;
      if (target) this.setEnabledAny(target.kind, target.key, true);
    },
    abortSwitch() { this.pendingSwitch = null; },
    // Labels for the confirm dialog, which must name whichever provider
    // (fixed or custom) is on each side of the swap.
    pendingSwitchLabel(side) {
      const p = side === "current"
          ? (this.activeProvider
              ? { kind: "fixed", key: this.activeProvider.providerKey }
              : { kind: "custom", key: this.activeCustomProvider && this.activeCustomProvider.id })
          : this.pendingSwitch;
      if (!p || !p.key) return "";
      return p.kind === "custom"
          ? (this.customProviders.find((c) => c.id === p.key) || {}).displayName || p.key
          : this.providerLabel(p.key);
    },

    async loadGwsSettings() {
      try {
        const res = await fetch("/api/v1/settings");
        if (!res.ok) return;
        this.showGwsSettings(await res.json());
      } catch { /* non-critical */ }
    },
    async saveGwsSettings() {
      if (!this.gwsForm.impersonationEmail.trim()) {
        this.gwsSaved = false;
        this.gwsError = t("identity.gws_err_email");
        return;
      }
      await this.sendGwsSettings({
        method: "PUT",
        headers: { "content-type": "application/json" },
        body: JSON.stringify(this.gwsForm),
      });
    },
    async clearGwsSettings() {
      if (!await confirmDialog(t("identity.gws_clear") + "?")) return;
      await this.sendGwsSettings({ method: "DELETE" });
    },
    async sendGwsSettings(request) {
      this.gwsSaving = true;
      this.gwsSaved = false;
      this.gwsError = null;
      try {
        const res = await fetch("/api/v1/settings/google-workspace", request);
        if (!res.ok) throw new Error(await errorTextOf(res));
        this.showGwsSettings(await res.json());
        this.gwsSaved = true;
      } catch (e) {
        this.gwsError = t("identity.gws_error", { error: e.message });
      } finally {
        this.gwsSaving = false;
      }
    },
    showGwsSettings(s) {
      this.gwsConfigured = !!s.googleWsConfigured;
      this.gwsReady = this.gwsConfigured && !!s.googleWsImpersonationEmail;
      // The stored key is never sent back; an empty field keeps it.
      this.gwsForm = { serviceAccountJson: "", impersonationEmail: s.googleWsImpersonationEmail || "" };
    },

    // -- generic OIDC providers (Okta/Auth0/Keycloak/any issuer, issue #69) --

    async loadCustomProviders() {
      try {
        const res = await fetch("/api/v1/identity/custom-providers");
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.customProviders = await res.json();
      } catch (e) {
        this.error = t("identity.error_load", { error: e.message });
      }
    },
    startCreateCustom(preset) {
      this.cancelEdit();
      this.customEditing = "new:" + preset;
      this.customDraft = { preset: preset === "custom" ? null : preset,
                            domain: "", issuerUrl: "", displayName: "",
                            clientId: "", clientSecret: "", allowedDomains: "" };
      this.customError = null;
    },
    startEditCustom(id) {
      const p = this.customProviders.find((x) => x.id === id);
      if (!p) return;
      this.cancelEdit();
      this.customEditing = id;
      this.customDraft = { preset: p.preset, domain: "", issuerUrl: p.issuerUrl,
                            displayName: p.displayName, clientId: p.clientId || "",
                            clientSecret: "", allowedDomains: p.allowedDomains || "" };
      this.customError = null;
    },
    cancelCustomEdit() {
      this.customEditing = null;
      this.customDraft = null;
      this.customError = null;
    },
    async saveCustomDraft() {
      if (!this.customEditing || !this.customDraft) return;
      this.customSaving = true;
      this.customError = null;
      try {
        const isNew = this.customEditing.startsWith("new:");
        const body = isNew
            ? { preset: this.customDraft.preset, domain: this.customDraft.domain,
                issuerUrl: this.customDraft.preset ? null : this.customDraft.issuerUrl,
                displayName: this.customDraft.displayName,
                clientId: this.customDraft.clientId, clientSecret: this.customDraft.clientSecret,
                allowedDomains: this.customDraft.allowedDomains }
            : { displayName: this.customDraft.displayName, issuerUrl: this.customDraft.issuerUrl,
                clientId: this.customDraft.clientId, allowedDomains: this.customDraft.allowedDomains,
                ...(this.customDraft.clientSecret ? { clientSecret: this.customDraft.clientSecret } : {}) };
        const res = await fetch(
            isNew ? "/api/v1/identity/custom-providers" : "/api/v1/identity/custom-providers/" + this.customEditing,
            { method: isNew ? "POST" : "PUT", headers: { "content-type": "application/json" }, body: JSON.stringify(body) });
        if (!res.ok) {
          const err = await res.json().catch(() => ({}));
          throw new Error(err.error || ("HTTP " + res.status));
        }
        await this.loadCustomProviders();
        this.cancelCustomEdit();
      } catch (e) {
        this.customError = t("identity.error_save", { error: e.message });
      } finally {
        this.customSaving = false;
      }
    },
    async setCustomEnabled(id, enabled) {
      this.error = null;
      try {
        const res = await fetch("/api/v1/identity/custom-providers/" + id, {
          method: "PUT", headers: { "content-type": "application/json" }, body: JSON.stringify({ enabled }),
        });
        if (!res.ok) {
          const err = await res.json().catch(() => ({}));
          throw new Error(err.error || ("HTTP " + res.status));
        }
        await Promise.all([this.load(), this.loadCustomProviders()]);
      } catch (e) {
        this.error = t("identity.error_toggle", { error: e.message });
      }
    },
    async deleteCustomProvider(id) {
      if (!await confirmDialog(t("identity.custom_delete_confirm"))) return;
      this.error = null;
      try {
        const res = await fetch("/api/v1/identity/custom-providers/" + id, { method: "DELETE" });
        if (!res.ok) {
          const err = await res.json().catch(() => ({}));
          throw new Error(err.error || ("HTTP " + res.status));
        }
        await this.loadCustomProviders();
      } catch (e) {
        this.error = t("identity.error_toggle", { error: e.message });
      }
    },
    async rediscoverCustom(id) {
      this.customRediscovering = true;
      this.error = null;
      try {
        const res = await fetch("/api/v1/identity/custom-providers/" + id + "/rediscover",
            { method: "POST", headers: { "content-type": "application/json" } });
        if (!res.ok) {
          const err = await res.json().catch(() => ({}));
          throw new Error(err.error || ("HTTP " + res.status));
        }
        await this.loadCustomProviders();
      } catch (e) {
        this.error = t("identity.error_toggle", { error: e.message });
      } finally {
        this.customRediscovering = false;
      }
    },
    customPresetLabel(preset) {
      if (preset === "auth0") return t("identity.custom_preset_auth0");
      if (preset === "okta") return t("identity.custom_preset_okta");
      return t("identity.custom_preset_generic");
    },
    customDomainPlaceholder(preset) {
      return preset === "auth0" ? "your-tenant.auth0.com" : "your-org.okta.com";
    },
    // The display-name field's placeholder used to hard-code "Keycloak"
    // regardless of which tile the admin picked — misleading on the
    // Auth0/Okta presets, which have their own obvious example name.
    // "Keycloak" stays the example for the generic/custom preset, since
    // that one has no single canonical provider to suggest instead.
    customDisplayNamePlaceholder(preset) {
      if (preset === "auth0") return "Auth0";
      if (preset === "okta") return "Okta";
      return "Keycloak";
    },

    isConfigured,
    secretStatusKey,
    secretPlaceholder(p) {
      if (p && p.clientSecretSet) return t("identity.secret_ph_set");
      return t(p && p.certificateInUse ? "identity.secret_not_needed" : "identity.secret_ph_unset");
    },

    adminConsentUrl(p) {
      if (p.providerKey !== "microsoft" || !p.tenantId || !p.clientId) return null;
      const redirect = encodeURIComponent(this.redirectUriFor("microsoft"));
      return "https://login.microsoftonline.com/" + p.tenantId
        + "/adminconsent?client_id=" + encodeURIComponent(p.clientId)
        + "&redirect_uri=" + redirect;
    },
  },
  template: `
    <div class="page-header">
      <div>
        <h1>{{ t('identity.title') }}</h1>
        <p class="page-sub">{{ t('identity.subtitle') }}</p>
      </div>
    </div>

    <div v-if="error" class="error-banner">{{ error }}</div>
    <div v-if="loading" class="field-hint">{{ t('common.loading') }}</div>

    <template v-else>
      <!-- ====================== HERO ====================== -->
      <!-- A) Aktiver Provider, nicht im Edit-Modus -->
      <section v-if="activeProvider && editing !== activeProvider.providerKey" class="card identity-hero">
        <div class="identity-hero-main">
          <div :class="['idp-logo', 'idp-logo--lg', 'idp-logo--' + activeProvider.providerKey]">
            <span v-if="activeProvider.providerKey === 'microsoft'" class="oauth-mark oauth-mark--ms" aria-hidden="true">
              <span></span><span></span><span></span><span></span>
            </span>
            <span v-else class="oauth-mark oauth-mark--google" aria-hidden="true">G</span>
          </div>
          <div class="identity-hero-text">
            <div class="eyebrow">{{ t('identity.active') }}</div>
            <h2>{{ providerLabel(activeProvider.providerKey) }}</h2>
            <div class="muted mono" style="font-size: var(--text-sm)">{{ providerSubtitle(activeProvider) }}</div>
          </div>
          <div class="identity-hero-status">
            <span class="badge badge-success status-pill">
              <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <circle cx="12" cy="12" r="10"/><path d="m8 12 3 3 5-6"/>
              </svg>
              {{ t('identity.connected') }}
            </span>
          </div>
        </div>

        <dl class="identity-hero-meta">
          <div><dt>{{ t('identity.domains') }}</dt><dd class="mono">{{ activeProvider.allowedDomains || "—" }}</dd></div>
          <div v-if="activeProvider.providerKey === 'microsoft'">
            <dt>{{ t('identity.tenant') }}</dt><dd class="mono">{{ activeProvider.tenantId || "—" }}</dd>
          </div>
          <div><dt>{{ t('identity.client_id') }}</dt><dd class="mono">{{ activeProvider.clientId || "—" }}</dd></div>
          <div><dt>{{ t('identity.secret') }}</dt><dd>{{ t(secretStatusKey(activeProvider)) }}</dd></div>
        </dl>

        <div class="identity-hero-actions">
          <button class="btn btn-secondary btn-sm" @click="startEdit(activeProvider.providerKey)">{{ t('identity.btn_edit') }}</button>
          <button class="btn btn-ghost btn-sm" @click="setEnabled(activeProvider.providerKey, false)">{{ t('identity.btn_disable') }}</button>
        </div>

        <!-- Outcome of the admin-consent round trip (#81). Microsoft returns
             here with admin_consent=True and no code; that is a completed
             consent, not a failed login. -->
        <div v-if="consentNotice" class="callout" :class="consentNotice.granted ? 'callout-ok' : 'callout-warning'"
             style="margin-top: var(--space-4)">
          <div>
            <strong>{{ consentNotice.granted ? t('identity.consent_granted') : t('identity.consent_declined') }}</strong>
            <p style="margin: var(--space-2) 0 0">
              {{ consentNotice.granted ? t('identity.consent_granted_desc') : t('identity.consent_declined_desc') }}
              <span v-if="consentNotice.detail" class="mono" style="display: block; margin-top: var(--space-2); font-size: var(--text-xs)">{{ consentNotice.detail }}</span>
            </p>
          </div>
        </div>

        <div v-if="adminConsentUrl(activeProvider)" class="callout callout-info" style="margin-top: var(--space-4)">
          <div>
            <strong>{{ t('identity.consent_title') }}</strong>
            <p style="margin: var(--space-2) 0 var(--space-3)">
              {{ t('identity.consent_desc') }}
            </p>
            <div style="display: flex; gap: var(--space-2); flex-wrap: wrap">
              <a :href="adminConsentUrl(activeProvider)" target="_blank" rel="noopener" class="btn btn-secondary btn-sm">
                {{ t('identity.consent_btn') }}
              </a>
              <!-- Names the field at fault instead of leaving the first wrong
                   value to surface as a login error later (#81). -->
              <button class="btn btn-ghost btn-sm" :disabled="testing"
                      @click="runConfigTest(activeProvider.providerKey)">
                {{ testing ? t('identity.test_running') : t('identity.test_btn') }}
              </button>
            </div>
          </div>
        </div>

        <div v-if="testError" class="error-banner" style="margin-top: var(--space-3)">{{ testError }}</div>

        <div v-if="activeProvider.providerKey === 'microsoft'" style="margin-top: var(--space-4)">
          <entra-certificate-panel @changed="load" />
        </div>

        <!-- Account status at the provider → Islandr (BR-056). Off by default: it needs a permission
             sign-in does not (Entra: User.Read.All; Google: the import's service account) and calls
             the provider on a timer. -->
        <div class="callout callout-info" style="margin-top: var(--space-4)">
          <div style="width: 100%">
            <label style="display: flex; gap: var(--space-2); align-items: center; font-weight: 600">
              <input type="checkbox" :checked="activeProvider.syncAccountStatus"
                     :disabled="syncSaving || (syncLacksImport && !activeProvider.syncAccountStatus)"
                     @change="setSync({ syncAccountStatus: $event.target.checked })" />
              {{ t('identity.sync_title_' + activeProvider.providerKey) }}
            </label>
            <p style="margin: var(--space-2) 0 0">{{ t('identity.sync_desc_' + activeProvider.providerKey) }}</p>
            <div v-if="syncLacksImport" style="margin-top: var(--space-2)"
                 :style="activeProvider.syncAccountStatus ? 'color: var(--warning-fg)' : ''">
              <span aria-hidden="true">{{ activeProvider.syncAccountStatus ? '✕' : '–' }}</span>
              {{ t(activeProvider.syncAccountStatus ? 'identity.sync_stopped_no_import' : 'identity.sync_needs_import') }}
            </div>
            <template v-else-if="activeProvider.syncAccountStatus">
              <div style="display: flex; gap: var(--space-3); align-items: center; flex-wrap: wrap; margin-top: var(--space-3)">
                <label for="syncInterval" class="field-hint">{{ t('identity.sync_interval') }}</label>
                <select id="syncInterval" class="input" style="width: auto" :disabled="syncSaving"
                        :value="activeProvider.syncIntervalMinutes"
                        @change="setSync({ syncIntervalMinutes: Number($event.target.value) })">
                  <option v-for="m in syncIntervals" :key="m" :value="m">{{ t('identity.sync_every', { n: m }) }}</option>
                </select>
                <button class="btn btn-ghost btn-sm" :disabled="syncRunning" @click="runSyncNow">
                  {{ syncRunning ? t('identity.sync_running') : t('identity.sync_now') }}
                </button>
              </div>
              <div style="margin-top: var(--space-2)"
                   :style="activeProvider.lastSyncStatus && activeProvider.lastSyncStatus !== 'ok' ? 'color: var(--warning-fg)' : ''">
                <span aria-hidden="true">{{ !activeProvider.lastSyncAt ? '–' : (activeProvider.lastSyncStatus === 'ok' ? '✓' : '✕') }}</span>
                {{ syncStatusText(activeProvider) }}
              </div>
              <div v-if="activeProvider.lastSyncNotFound > 0" style="margin-top: var(--space-1)">
                <span aria-hidden="true">–</span>
                {{ t('identity.sync_not_found', { n: activeProvider.lastSyncNotFound }) }}
              </div>
            </template>
            <div v-if="syncError" class="error-banner" style="margin-top: var(--space-2)">{{ syncError }}</div>
          </div>
        </div>

        <div v-if="testReport" class="callout" :class="testReport.ok ? 'callout-ok' : 'callout-warning'"
             style="margin-top: var(--space-3)">
          <div style="width: 100%">
            <div style="display: flex; align-items: center; justify-content: space-between; gap: var(--space-3)">
              <strong>{{ testReport.ok ? t('identity.test_all_ok') : t('identity.test_has_failures') }}</strong>
              <button class="btn btn-ghost btn-sm" @click="dismissTest()">{{ t('common.close') }}</button>
            </div>
            <!-- Status is icon + word, never colour alone. -->
            <ul style="list-style: none; margin: var(--space-3) 0 0; padding: 0; display: grid; gap: var(--space-2)">
              <li v-for="c in testReport.checks" :key="c.field"
                  style="display: grid; grid-template-columns: 20px 1fr; gap: var(--space-2); align-items: start">
                <span aria-hidden="true" style="line-height: 1.5">{{ c.status === 'ok' ? '✓' : (c.status === 'failed' ? '✕' : '–') }}</span>
                <span>
                  <strong>{{ testFieldLabel(c.field) }}</strong>
                  <span style="color: var(--fg3)"> — {{ t('identity.test_status_' + c.status) }}</span>
                  <span v-if="c.code" class="mono" style="font-size: var(--text-xs); color: var(--fg3)"> ({{ c.code }})</span>
                  <div style="color: var(--fg2); margin-top: 2px">{{ c.message }}</div>
                </span>
              </li>
            </ul>
            <div class="mono" style="font-size: var(--text-xs); color: var(--fg3); margin-top: var(--space-3)">
              {{ t('identity.test_redirect_uri') }}: {{ testReport.redirectUri }}
            </div>
          </div>
        </div>
      </section>

      <!-- A2) Aktiver Custom-Provider (issue #69) — eigener, schlankerer Hero,
           weil das Feldset (Issuer-URL/Discovery statt Tenant) zu abweichend
           ist, um den MS/Google-Hero wiederzuverwenden. -->
      <section v-else-if="activeCustomProvider && customEditing !== activeCustomProvider.id"
               class="card identity-hero">
        <div class="identity-hero-main">
          <div class="idp-logo idp-logo--lg idp-logo--custom">
            <Icon name="identity" :size="24" />
          </div>
          <div class="identity-hero-text">
            <div class="eyebrow">{{ t('identity.active') }}</div>
            <h2>{{ activeCustomProvider.displayName }}</h2>
            <div class="muted mono" style="font-size: var(--text-sm)">{{ activeCustomProvider.issuerUrl }}</div>
          </div>
          <div class="identity-hero-status">
            <span class="badge badge-success status-pill">
              <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <circle cx="12" cy="12" r="10"/><path d="m8 12 3 3 5-6"/>
              </svg>
              {{ t('identity.connected') }}
            </span>
          </div>
        </div>
        <dl class="identity-hero-meta">
          <div><dt>{{ t('identity.domains') }}</dt><dd class="mono">{{ activeCustomProvider.allowedDomains || "—" }}</dd></div>
          <div><dt>{{ t('identity.client_id') }}</dt><dd class="mono">{{ activeCustomProvider.clientId || "—" }}</dd></div>
          <div><dt>{{ t('identity.secret') }}</dt><dd>{{ t(secretStatusKey(activeCustomProvider)) }}</dd></div>
        </dl>
        <div class="identity-hero-actions">
          <button class="btn btn-secondary btn-sm" @click="startEditCustom(activeCustomProvider.id)">{{ t('identity.btn_edit') }}</button>
          <button class="btn btn-ghost btn-sm" @click="setCustomEnabled(activeCustomProvider.id, false)">{{ t('identity.btn_disable') }}</button>
        </div>
      </section>

      <!-- B) Empty-Hero: kein Provider aktiv -->
      <section v-else-if="!editing && !customEditing" class="card identity-hero identity-hero--empty">
        <div class="eyebrow">{{ t('identity.step1') }}</div>
        <h2>{{ t('identity.choose_title') }}</h2>
        <p class="field-hint">
          {{ t('identity.choose_desc') }}
        </p>
        <div class="identity-choice-grid">
          <button v-for="key in ['microsoft', 'google']" :key="key" type="button"
                  class="identity-choice" @click="startEdit(key)">
            <span :class="['idp-logo', 'idp-logo--xl', 'idp-logo--' + key]">
              <span v-if="key === 'microsoft'" class="oauth-mark oauth-mark--ms" aria-hidden="true">
                <span></span><span></span><span></span><span></span>
              </span>
              <span v-else class="oauth-mark oauth-mark--google" aria-hidden="true">G</span>
            </span>
            <span class="identity-choice-label">{{ providerLabel(key) }}</span>
            <span v-if="isConfigured(providers.find((x) => x.providerKey === key) || {})"
                  class="eyebrow identity-choice-hint">{{ t('identity.draft') }}</span>
          </button>
          <!-- Auth0/Okta/generic: plain text + a neutral icon, not the
               official colored logo artwork — these two are B2B IdPs with no
               published "any RP may use our button" permission the way
               Microsoft/Google's consumer sign-in kits grant (see #69). -->
          <button v-for="preset in ['auth0', 'okta', 'custom']" :key="preset" type="button"
                  class="identity-choice" @click="startCreateCustom(preset)">
            <span class="idp-logo idp-logo--xl idp-logo--custom">
              <Icon name="identity" :size="28" />
            </span>
            <span class="identity-choice-label">{{ customPresetLabel(preset) }}</span>
          </button>
        </div>
      </section>

      <!-- ====================== EDIT-FORM ====================== -->
      <section v-if="editing" class="card identity-hero identity-edit">
        <div class="identity-hero-main">
          <div :class="['idp-logo', 'idp-logo--lg', 'idp-logo--' + editing]">
            <span v-if="editing === 'microsoft'" class="oauth-mark oauth-mark--ms" aria-hidden="true">
              <span></span><span></span><span></span><span></span>
            </span>
            <span v-else class="oauth-mark oauth-mark--google" aria-hidden="true">G</span>
          </div>
          <div class="identity-hero-text">
            <div class="eyebrow">{{ t('identity.config') }}</div>
            <h2>{{ providerLabel(editing) }}</h2>
            <div class="field-hint" style="font-size: var(--text-sm)">
              {{ t('identity.setup_intro_a') }}<template v-if="editing === 'microsoft'">{{ t('identity.setup_intro_ms') }}</template><template v-else>{{ t('identity.setup_intro_google') }}</template>{{ t('identity.setup_intro_b') }}
            </div>
          </div>
        </div>

        <div v-if="anyProviderActive && !(activeProvider && activeProvider.providerKey === editing)"
             class="callout callout-warning" style="margin-bottom: var(--space-4)">
          {{ t('identity.edit_replaces', { current: pendingSwitchLabel('current') }) }}
        </div>

        <div class="field">
          <label>{{ t('identity.redirect') }}</label>
          <div style="display:flex; gap: var(--space-2); align-items:flex-start; margin-bottom: var(--space-2)">
            <pre class="code-block" style="flex:1; min-width:0; margin:0">{{ redirectUriFor(editing) }}</pre>
            <button type="button" class="btn btn-ghost btn-sm"
                    :aria-label="t('common.copy')"
                    :title="redirectCopyFailed ? t('common.copy_failed') : (redirectCopied ? t('common.copied') : t('common.copy'))"
                    @click="copyRedirectUri(redirectUriFor(editing))">
              <Icon :name="redirectCopied ? 'check' : 'copy'" :size="14" />
            </button>
          </div>
          <div class="field-hint">{{ t('identity.redirect_hint') }}</div>
        </div>

        <div class="form-grid">
          <div class="field">
            <label>{{ t('identity.client_id') }}</label>
            <input class="input mono" type="text" v-model="draft.clientId"
                   :placeholder="editing === 'microsoft' ? 'Application (client) ID' : 'OAuth 2.0 Client ID'" />
          </div>

          <div class="field">
            <label>{{ t('identity.secret') }}</label>
            <input class="input mono" type="password" v-model="draft.clientSecret"
                   :placeholder="secretPlaceholder(editingProvider)" />
            <div class="field-hint">{{ t('identity.secret_hint') }}</div>
          </div>

          <div v-if="editing === 'microsoft'" class="field field-full">
            <label>{{ t('identity.tenant') }}</label>
            <input class="input mono" type="text" v-model="draft.tenantId"
                   placeholder="11111111-2222-3333-4444-555555555555" />
            <div class="field-hint">{{ t('identity.tenant_hint') }}</div>
          </div>

          <entra-certificate-panel v-if="editing === 'microsoft'" @changed="load" />

          <div class="field field-full">
            <label>{{ t('identity.domains') }} <span class="muted" style="font-family: var(--font-sans); text-transform: none; letter-spacing: 0">(optional)</span></label>
            <input class="input mono" type="text" v-model="draft.allowedDomains"
                   placeholder="firma.de, tochter.de" />
            <div class="field-hint">{{ t('identity.domains_hint') }}</div>
          </div>
        </div>

        <div class="identity-hero-actions">
          <button class="btn btn-primary btn-sm" :disabled="saving" @click="saveDraft">
            {{ saving ? t('identity.btn_saving') : t('identity.btn_save') }}
          </button>
          <button class="btn btn-ghost btn-sm" :disabled="saving" @click="cancelEdit">{{ t('identity.btn_cancel') }}</button>
        </div>
      </section>

      <!-- ============== CUSTOM-OIDC EDIT/CREATE-FORM (issue #69) ============== -->
      <section v-if="customEditing" class="card identity-hero identity-edit">
        <div class="identity-hero-main">
          <div class="idp-logo idp-logo--lg idp-logo--custom">
            <Icon name="identity" :size="24" />
          </div>
          <div class="identity-hero-text">
            <div class="eyebrow">{{ t('identity.config') }}</div>
            <h2>{{ customCreatingPreset ? customPresetLabel(customCreatingPreset) : (editingCustomProvider && editingCustomProvider.displayName) }}</h2>
            <div class="field-hint" style="font-size: var(--text-sm)">{{ t('identity.custom_setup_intro') }}</div>
          </div>
        </div>

        <div v-if="customError" class="error-banner" style="margin-bottom: var(--space-4)">{{ customError }}</div>

        <div v-if="anyProviderActive && !(editingCustomProvider && editingCustomProvider.enabled)"
             class="callout callout-warning" style="margin-bottom: var(--space-4)">
          {{ t('identity.edit_replaces', { current: pendingSwitchLabel('current') }) }}
        </div>

        <div class="form-grid">
          <div class="field field-full">
            <label>{{ t('identity.custom_display_name') }}</label>
            <input class="input" type="text" v-model="customDraft.displayName" :placeholder="customDisplayNamePlaceholder(customCreatingPreset)" />
          </div>

          <!-- Auth0/Okta preset: just a domain, issuer templated server-side. -->
          <div v-if="customCreatingPreset && customCreatingPreset !== 'custom'" class="field field-full">
            <label>{{ t('identity.custom_domain') }}</label>
            <input class="input mono" type="text" v-model="customDraft.domain"
                   :placeholder="customDomainPlaceholder(customCreatingPreset)" />
            <div class="field-hint">{{ t('identity.custom_domain_hint') }}</div>
          </div>
          <!-- Generic: full issuer URL, pasted directly. -->
          <div v-else class="field field-full">
            <label>{{ t('identity.custom_issuer_url') }}</label>
            <input class="input mono" type="text" v-model="customDraft.issuerUrl"
                   placeholder="https://idp.example.com" />
            <div class="field-hint">{{ t('identity.custom_issuer_url_hint') }}</div>
          </div>

          <div class="field">
            <label>{{ t('identity.client_id') }}</label>
            <input class="input mono" type="text" v-model="customDraft.clientId" placeholder="OAuth 2.0 Client ID" />
          </div>
          <div class="field">
            <label>{{ t('identity.secret') }}</label>
            <input class="input mono" type="password" v-model="customDraft.clientSecret"
                   :placeholder="secretPlaceholder(editingCustomProvider)" />
          </div>
          <div class="field field-full">
            <label>{{ t('identity.domains') }} <span class="muted" style="font-family: var(--font-sans); text-transform: none; letter-spacing: 0">(optional)</span></label>
            <input class="input mono" type="text" v-model="customDraft.allowedDomains" placeholder="firma.de, tochter.de" />
            <div class="field-hint">{{ t('identity.domains_hint') }}</div>
          </div>
        </div>

        <div v-if="editingCustomProvider" class="field" style="margin-bottom: var(--space-4)">
          <label>{{ t('identity.custom_discovery_status') }}</label>
          <div class="mono" style="font-size: var(--text-sm)">
            <span v-if="editingCustomProvider.discovered" style="color: var(--success-fg)">{{ t('identity.custom_discovered') }}</span>
            <span v-else class="field-hint">{{ t('identity.custom_not_discovered') }}</span>
          </div>
        </div>

        <div class="identity-hero-actions">
          <button class="btn btn-primary btn-sm" :disabled="customSaving" @click="saveCustomDraft">
            {{ customSaving ? t('identity.btn_saving') : t('identity.btn_save') }}
          </button>
          <button v-if="editingCustomProvider" class="btn btn-secondary btn-sm" :disabled="customRediscovering"
                  @click="rediscoverCustom(editingCustomProvider.id)">
            {{ customRediscovering ? t('identity.custom_rediscovering') : t('identity.custom_rediscover') }}
          </button>
          <button class="btn btn-ghost btn-sm" :disabled="customSaving" @click="cancelCustomEdit">{{ t('identity.btn_cancel') }}</button>
        </div>
      </section>

      <!-- ====================== STRIP-KARTEN ====================== -->
      <div class="identity-strips">
        <div v-for="p in otherProviders" :key="p.providerKey" class="identity-strip">
          <span :class="['idp-logo', 'idp-logo--sm', 'idp-logo--' + p.providerKey]">
            <span v-if="p.providerKey === 'microsoft'" class="oauth-mark oauth-mark--ms" aria-hidden="true">
              <span></span><span></span><span></span><span></span>
            </span>
            <span v-else class="oauth-mark oauth-mark--google" aria-hidden="true">G</span>
          </span>
          <div class="identity-strip-text">
            <div class="identity-strip-name">{{ providerLabel(p.providerKey) }}</div>
            <div class="field-hint">
              <template v-if="isConfigured(p) && anyProviderActive">{{ t('identity.strip_inactive') }}</template>
              <template v-else-if="isConfigured(p)">{{ t('identity.strip_active') }}</template>
              <template v-else>{{ t('identity.strip_none') }}</template>
            </div>
          </div>
          <div class="identity-strip-actions">
            <!-- Kein Provider ist aktiv → nur Wechsel-Button wenn konfiguriert -->
            <template v-if="!anyProviderActive">
              <button v-if="isConfigured(p)" class="btn btn-ghost btn-sm"
                      @click="requestActivate(p.providerKey)">
                {{ t('identity.btn_activate') }}
              </button>
              <button class="btn btn-secondary btn-sm" @click="startEdit(p.providerKey)">
                {{ isConfigured(p) ? t('identity.btn_edit') : t('identity.btn_setup') }}
              </button>
            </template>
            <!-- Irgendein Provider (fest oder custom) ist aktiv → nur Wechsel anbieten, kein Setup -->
            <template v-else>
              <span class="field-hint">
                {{ t('identity.strip_blocked') }}
              </span>
              <button v-if="isConfigured(p)" class="btn btn-ghost btn-sm"
                      @click="requestActivate(p.providerKey)">
                {{ t('identity.btn_use') }}
              </button>
            </template>
          </div>
        </div>

        <!-- Weitere OIDC-Provider (Okta/Auth0/Keycloak/beliebig, issue #69) -->
        <div v-for="p in otherCustomProviders" :key="p.id" class="identity-strip">
          <span class="idp-logo idp-logo--sm idp-logo--custom">
            <Icon name="identity" :size="16" />
          </span>
          <div class="identity-strip-text">
            <div class="identity-strip-name">{{ p.displayName }}</div>
            <div class="field-hint">
              <template v-if="p.discovered && p.clientSecretSet && anyProviderActive">{{ t('identity.strip_inactive') }}</template>
              <template v-else-if="p.discovered && p.clientSecretSet">{{ t('identity.strip_active') }}</template>
              <template v-else>{{ t('identity.strip_none') }}</template>
            </div>
          </div>
          <div class="identity-strip-actions">
            <template v-if="!anyProviderActive">
              <button v-if="p.discovered && p.clientSecretSet" class="btn btn-ghost btn-sm"
                      @click="requestActivateAny('custom', p.id)">
                {{ t('identity.btn_activate') }}
              </button>
              <button class="btn btn-secondary btn-sm" @click="startEditCustom(p.id)">{{ t('identity.btn_edit') }}</button>
              <button class="btn btn-ghost btn-sm" @click="deleteCustomProvider(p.id)" :title="t('identity.btn_delete')">
                <Icon name="trash" :size="14" />
              </button>
            </template>
            <template v-else>
              <span class="field-hint">
                {{ t('identity.strip_blocked') }}
              </span>
              <button v-if="p.discovered && p.clientSecretSet" class="btn btn-ghost btn-sm"
                      @click="requestActivateAny('custom', p.id)">
                {{ t('identity.btn_use') }}
              </button>
            </template>
          </div>
        </div>

        <!-- Add another custom OIDC provider (issue #69). Must stay reachable
             even when a provider is already active or configured — the
             Auth0/Okta/Custom tiles used to live only in the empty-hero
             (state B above), which never renders once any provider (fixed or
             custom) is active. That silently hid the setup path entirely for
             anyone who already had e.g. Google Workspace configured. -->
        <div class="identity-strip identity-strip--add">
          <span class="idp-logo idp-logo--sm idp-logo--custom">
            <Icon name="identity" :size="16" />
          </span>
          <div class="identity-strip-text">
            <div class="identity-strip-name">{{ t('identity.add_another_title') }}</div>
            <div class="field-hint">{{ t('identity.add_another_desc') }}</div>
          </div>
          <div class="identity-strip-actions">
            <button v-for="preset in ['auth0', 'okta', 'custom']" :key="preset"
                    class="btn btn-ghost btn-sm" @click="startCreateCustom(preset)">
              {{ customPresetLabel(preset) }}
            </button>
          </div>
        </div>

        <!-- Lokal-Admin: immer da, immer als Sicherheitsanker -->
        <div class="identity-strip identity-strip--local">
          <span class="idp-logo idp-logo--sm idp-logo--local" aria-hidden="true">
            <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor"
                 stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
              <path d="M21 2v6h-6"/><path d="M3 12a9 9 0 0 1 15-6.7L21 8"/>
              <circle cx="12" cy="15" r="2"/><path d="M12 17v3"/><path d="M8 13v-2a4 4 0 0 1 8 0v2"/>
            </svg>
          </span>
          <div class="identity-strip-text">
            <div class="identity-strip-name">{{ t('identity.local_label') }}</div>
            <div class="field-hint">
              {{ t('identity.local_desc') }}
            </div>
          </div>
        </div>
      </div>

      <!-- ========= GOOGLE WORKSPACE DIRECTORY IMPORT CONFIG ========= -->
      <template v-if="providers.some(p => p.providerKey === 'google')">
        <h2 style="margin-top: var(--space-8); margin-bottom: var(--space-3); font-size: var(--text-md)">{{ t('identity.gws_section') }}</h2>
        <p class="field-hint" style="font-size: var(--text-sm); margin-bottom: var(--space-4)">{{ t('identity.gws_desc') }}</p>
        <div class="card card-pad" style="max-width: 560px">
          <div v-if="gwsError" class="error-banner" style="margin-bottom: var(--space-3)">{{ gwsError }}</div>
          <div v-if="gwsSaved" style="margin-bottom: var(--space-3); font-size: var(--text-sm); color: var(--success-fg)">{{ t('identity.gws_saved') }}</div>
          <p style="font-size: var(--text-sm); margin-bottom: var(--space-4)">
            <span v-if="gwsConfigured" style="color: var(--success-fg)">{{ t('identity.gws_configured') }}</span>
            <span v-else class="field-hint">{{ t('identity.gws_not_configured') }}</span>
          </p>
          <div class="field">
            <label>{{ t('identity.gws_sa_json') }}</label>
            <textarea class="input" rows="4"
                      style="font-family: var(--font-mono); font-size: var(--text-xs); resize: vertical"
                      v-model="gwsForm.serviceAccountJson"
                      :placeholder="t('identity.gws_sa_json_ph')" />
            <span v-if="gwsConfigured" class="field-hint" style="display: block; margin-top: var(--space-1)">{{ t('identity.gws_sa_json_keep') }}</span>
            <span class="field-hint" style="display: block; margin-top: var(--space-1)">
              {{ t('identity.gws_sa_json_hint') }}
              <a href="https://console.cloud.google.com/iam-admin/serviceaccounts" target="_blank" rel="noopener">console.cloud.google.com</a>
            </span>
          </div>
          <div class="field" style="margin-bottom: var(--space-5)">
            <label>{{ t('identity.gws_email') }}</label>
            <input class="input" type="email"
                   v-model="gwsForm.impersonationEmail"
                   :placeholder="t('identity.gws_email_ph')" />
            <span class="field-hint" style="display: block; margin-top: var(--space-1)">{{ t('identity.gws_email_hint') }}</span>
          </div>
          <div style="display: flex; gap: var(--space-3)">
            <button class="btn btn-primary btn-sm" :disabled="gwsSaving" @click="saveGwsSettings">
              {{ gwsSaving ? t('identity.gws_saving') : t('identity.gws_save') }}
            </button>
            <button v-if="gwsConfigured" class="btn btn-ghost btn-sm" @click="clearGwsSettings">
              {{ t('identity.gws_clear') }}
            </button>
          </div>
        </div>
      </template>

      <!-- ====================== CONFIRM-DIALOG ====================== -->
      <div v-if="pendingSwitch" class="modal-backdrop" @click.self="abortSwitch">
        <div class="modal modal-sm" role="dialog" aria-modal="true">
          <div class="modal-header">
            <h2>{{ t('identity.confirm_switch_title') }}</h2>
            <button class="btn btn-ghost btn-sm" @click="abortSwitch">✕</button>
          </div>
          <div class="modal-body">
            <p>
              {{ t('identity.confirm_switch', { current: pendingSwitchLabel('current'), next: pendingSwitchLabel('pending') }) }}
            </p>
            <p class="field-hint" style="font-size: var(--text-sm)">
              {{ t('identity.confirm_info') }}
            </p>
          </div>
          <div class="modal-footer">
            <button class="btn btn-ghost btn-sm" @click="abortSwitch">{{ t('identity.confirm_cancel') }}</button>
            <button class="btn btn-primary btn-sm" @click="confirmSwitch">{{ t('identity.confirm_ok') }}</button>
          </div>
        </div>
      </div>
    </template>
  `,
});
