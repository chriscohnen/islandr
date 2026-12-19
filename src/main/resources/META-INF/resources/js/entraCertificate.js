import { defineComponent } from "vue";
import { t, formatDate } from "/js/i18n.js";
import { confirmDialog } from "/js/confirmDialog.js";

// Microsoft sign-in by certificate instead of client secret (entra-cert-auth). A panel of its own
// because it talks to its own endpoints and is shown in two places on the Identity page: under the
// active Microsoft provider and in its edit form. The private key never reaches the browser; the
// panel only ever sees thumbprints and dates.
const BASE = "/api/v1/identity/providers/microsoft/certificate";
const WARN_DAYS = 60;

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

export const EntraCertificatePanel = defineComponent({
  name: "EntraCertificatePanel",
  emits: ["changed"],
  data() {
    return { info: null, busy: false, error: null, result: null, resultNext: null };
  },
  mounted() { this.load(); },
  methods: {
    t(key, vars) { return t(key, vars); },
    formatDate(iso) { return formatDate(iso); },
    daysLeft(slot) {
      return Math.ceil((new Date(slot.notAfter).getTime() - Date.now()) / 86400000);
    },
    async load() {
      try {
        const res = await fetch(BASE);
        if (!res.ok) throw new Error(await errorTextOf(res));
        this.info = await res.json();
      } catch (e) {
        this.error = t("identity.cert_error", { error: e.message });
      }
    },
    // One request, then the new state: every action answers with the whole picture.
    async act(path, method, body) {
      this.busy = true;
      this.error = null;
      try {
        const res = await fetch(BASE + path, {
          method,
          headers: body ? { "content-type": "application/json" } : {},
          body: body ? JSON.stringify(body) : undefined,
        });
        if (!res.ok) throw new Error(await errorTextOf(res));
        this.info = await res.json();
        this.$emit("changed");
      } catch (e) {
        this.error = t("identity.cert_error", { error: e.message });
      } finally {
        this.busy = false;
      }
    },
    generate() { this.result = null; return this.act("/generate", "POST"); },
    prepare() { this.resultNext = null; return this.act("/prepare", "POST"); },
    discard() { this.resultNext = null; return this.act("/next", "DELETE"); },
    setMethod(method) { return this.act("/method", "PUT", { method }); },
    async switchOver() {
      if (!await confirmDialog(t("identity.cert_switch_confirm"))) return;
      this.result = null;
      this.resultNext = null;
      await this.act("/switch", "POST");
    },
    async removeSecret() {
      if (!await confirmDialog(t("identity.cert_remove_secret_confirm"))) return;
      await this.act("/secret", "DELETE");
    },
    async check(next) {
      this.busy = true;
      this.error = null;
      try {
        const res = await fetch(BASE + "/check" + (next ? "?next=true" : ""), { method: "POST" });
        if (!res.ok) throw new Error(await errorTextOf(res));
        const body = await res.json();
        if (next) this.resultNext = body; else this.result = body;
      } catch (e) {
        this.error = t("identity.cert_error", { error: e.message });
      } finally {
        this.busy = false;
      }
    },
    // The server reports in English; known outcomes map to localised text,
    // anything else (unreachable, unexpected code) shows the server message.
    msg(r) {
      const key = "identity.cert_msg_" + (r.status === "ok" ? "ok" : r.code);
      const text = r.status === "skipped" ? null : t(key);
      return text && text !== key ? text : r.message;
    },
    mark(r) { return r.status === "ok" ? "✓" : (r.status === "failed" ? "✕" : "–"); },
  },
  template: `
    <div class="field field-full entra-cert">
      <label>{{ t('identity.cert_title') }}</label>
      <p class="field-hint" style="margin: 0 0 var(--space-3)">{{ t('identity.cert_intro') }}</p>

      <div v-if="info">
        <div role="group" :aria-label="t('identity.cert_title')" style="display: flex; gap: var(--space-2); flex-wrap: wrap">
          <button type="button" class="btn btn-sm"
                  :class="info.authMethod === 'secret' ? 'btn-secondary' : 'btn-ghost'"
                  :aria-pressed="info.authMethod === 'secret'"
                  :disabled="busy || info.authMethod === 'secret' || !info.secretSet"
                  :title="!info.secretSet ? t('identity.cert_secret_missing') : ''"
                  @click="setMethod('secret')">{{ t('identity.cert_method_secret') }}</button>
          <button type="button" class="btn btn-sm"
                  :class="info.authMethod === 'certificate' ? 'btn-secondary' : 'btn-ghost'"
                  :aria-pressed="info.authMethod === 'certificate'"
                  :disabled="busy || info.authMethod === 'certificate' || !info.active"
                  :title="!info.active ? t('identity.cert_generate_first') : ''"
                  @click="setMethod('certificate')">{{ t('identity.cert_method_certificate') }}</button>
        </div>

        <div v-if="!info.active" style="margin-top: var(--space-3)">
          <div class="muted">{{ t('identity.cert_none') }}</div>
          <button type="button" class="btn btn-secondary btn-sm" style="margin-top: var(--space-2)"
                  :disabled="busy" @click="generate">{{ t('identity.cert_generate') }}</button>
        </div>

        <div v-else class="card" style="margin-top: var(--space-3); padding: var(--space-3)">
          <strong>{{ t('identity.cert_active') }}</strong>
          <dl style="margin: var(--space-2) 0 0; display: grid; gap: var(--space-1)">
            <div><dt class="muted" style="display: inline">{{ t('identity.cert_sha256') }}: </dt><dd class="mono" style="display: inline; word-break: break-all; font-size: var(--text-xs)">{{ info.active.sha256 }}</dd></div>
            <div><dt class="muted" style="display: inline">{{ t('identity.cert_sha1') }}: </dt><dd class="mono" style="display: inline; word-break: break-all; font-size: var(--text-xs)">{{ info.active.sha1 }}</dd></div>
            <div><dt class="muted" style="display: inline">{{ t('identity.cert_valid_until', { date: formatDate(info.active.notAfter) }) }}</dt>
              <dd class="mono" style="display: inline"> ({{ t('identity.cert_days_left', { n: daysLeft(info.active) }) }})</dd></div>
          </dl>
          <div v-if="daysLeft(info.active) <= 60" class="callout callout-warning" style="margin-top: var(--space-2)">
            <span aria-hidden="true">⚠</span>
            {{ daysLeft(info.active) < 0 ? t('identity.cert_expired') : t('identity.cert_expiring', { n: daysLeft(info.active) }) }}
          </div>
          <p class="field-hint" style="margin: var(--space-2) 0">{{ t('identity.cert_upload_hint') }}</p>
          <div style="display: flex; gap: var(--space-2); flex-wrap: wrap; align-items: center">
            <a class="btn btn-secondary btn-sm" href="/api/v1/identity/providers/microsoft/certificate/download" download>{{ t('identity.cert_download') }}</a>
            <button type="button" class="btn btn-ghost btn-sm" :disabled="busy" @click="check(false)">{{ t('identity.cert_check') }}</button>
            <button v-if="!info.next" type="button" class="btn btn-ghost btn-sm" :disabled="busy" @click="prepare">{{ t('identity.cert_prepare') }}</button>
            <button v-if="info.authMethod === 'certificate' && info.secretSet" type="button" class="btn btn-ghost btn-sm"
                    :disabled="busy" @click="removeSecret">{{ t('identity.cert_remove_secret') }}</button>
          </div>
          <div v-if="result" style="margin-top: var(--space-2)">
            <span aria-hidden="true">{{ mark(result) }}</span>
            <strong> {{ t('identity.test_status_' + result.status) }}</strong>
            <span v-if="result.code" class="mono" style="font-size: var(--text-xs); color: var(--fg3)"> ({{ result.code }})</span>
            <div style="color: var(--fg2)">{{ msg(result) }}</div>
          </div>
        </div>

        <div v-if="info.next" class="card" style="margin-top: var(--space-3); padding: var(--space-3)">
          <strong>{{ t('identity.cert_next') }}</strong>
          <dl style="margin: var(--space-2) 0 0; display: grid; gap: var(--space-1)">
            <div><dt class="muted" style="display: inline">{{ t('identity.cert_sha256') }}: </dt><dd class="mono" style="display: inline; word-break: break-all; font-size: var(--text-xs)">{{ info.next.sha256 }}</dd></div>
            <div><dt class="muted" style="display: inline">{{ t('identity.cert_sha1') }}: </dt><dd class="mono" style="display: inline; word-break: break-all; font-size: var(--text-xs)">{{ info.next.sha1 }}</dd></div>
          </dl>
          <p class="field-hint" style="margin: var(--space-2) 0">{{ t('identity.cert_next_hint') }}</p>
          <div style="display: flex; gap: var(--space-2); flex-wrap: wrap; align-items: center">
            <a class="btn btn-secondary btn-sm" href="/api/v1/identity/providers/microsoft/certificate/download?next=true" download>{{ t('identity.cert_download') }}</a>
            <button type="button" class="btn btn-ghost btn-sm" :disabled="busy" @click="check(true)">{{ t('identity.cert_check') }}</button>
            <button type="button" class="btn btn-secondary btn-sm" :disabled="busy" @click="switchOver">{{ t('identity.cert_switch') }}</button>
            <button type="button" class="btn btn-ghost btn-sm" :disabled="busy" @click="discard">{{ t('identity.cert_discard') }}</button>
          </div>
          <div v-if="resultNext" style="margin-top: var(--space-2)">
            <span aria-hidden="true">{{ mark(resultNext) }}</span>
            <strong> {{ t('identity.test_status_' + resultNext.status) }}</strong>
            <span v-if="resultNext.code" class="mono" style="font-size: var(--text-xs); color: var(--fg3)"> ({{ resultNext.code }})</span>
            <div style="color: var(--fg2)">{{ msg(resultNext) }}</div>
          </div>
        </div>

        <p v-if="info.active" class="field-hint" style="margin-top: var(--space-2)">{{ t('identity.cert_key_note') }}</p>
      </div>
      <div v-if="error" class="error-banner" style="margin-top: var(--space-2)">{{ error }}</div>
    </div>
  `,
});
