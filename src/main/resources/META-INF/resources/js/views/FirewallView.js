import { defineComponent } from "vue";
import { t, locale, relativeTime, formatDate } from "/js/i18n.js";

// /firewall — admin reads the authoritative nftables ruleset Islandr last
// applied + can force a resync. The display is read-only by design; rules
// are generated from DB state, so the way to "edit" a rule is to change
// the underlying grant / port / role / peer, which triggers a recompute.
export default defineComponent({
  name: "FirewallView",
  data() {
    return {
      lang: locale.current,
      data: null,
      loading: true,
      error: null,
      resyncing: false,
      resyncInfo: null,
      pollTimer: null,
    };
  },
  async mounted() {
    await this.load();
  },
  unmounted() {
    clearTimeout(this.pollTimer);
  },
  computed: { _lang() { return locale.current; } },
  methods: {
    t(key, vars) { return t(key, vars); },
    async load() {
      this.loading = true;
      this.error = null;
      try {
        const res = await fetch("/api/v1/firewall");
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.data = await res.json();
      } catch (e) {
        this.error = t("firewall.error_load", { error: e.message });
      } finally {
        this.loading = false;
      }
      this.followApply();
    },
    // A saved change reaches the kernel in the background (ADR-0037). While one is on its way,
    // look again every second until the page shows the outcome.
    followApply() {
      clearTimeout(this.pollTimer);
      if (!this.data || !this.data.applying) return;
      this.pollTimer = setTimeout(async () => {
        try {
          const res = await fetch("/api/v1/firewall");
          if (res.ok) this.data = await res.json();
        } catch { /* the next round, or the reload button, tells */ }
        this.followApply();
      }, 1000);
    },
    async resync() {
      this.resyncing = true;
      this.error = null;
      this.resyncInfo = null;
      try {
        const res = await fetch("/api/v1/firewall/resync", { method: "POST" });
        if (!res.ok) throw new Error("HTTP " + res.status);
        this.data = await res.json();
        this.resyncInfo = this.data.applying ? null
            : this.data.status === "ok"
            ? t("firewall.resync_ok", { n: this.data.ruleCount })
            : t("firewall.resync_fail");
        this.followApply();
      } catch (e) {
        this.error = t("firewall.error_resync", { error: e.message });
      } finally {
        this.resyncing = false;
      }
    },
    relativeTime(iso) { return relativeTime(iso); },
    formatDate(iso) { return formatDate(iso); },
    statusLabel(s) {
      if (s === "ok") return t("firewall.status_ok");
      if (s === "failed") return t("firewall.status_fail");
      return t("firewall.status_never");
    },
    driftBadge(s) {
      if (s === "unchanged") return "badge-success";
      if (s === "changed") return "badge-warning";
      return "badge-neutral";
    },
    // "chain byhand" -> the command that removes it
    deleteCommand(f) {
      const [kind, name] = f.split(" ");
      return `sudo nft delete ${kind} inet islandr ${name}`;
    },
    driftText(d) {
      if (d.tableMissing) return t("firewall.drift_table_missing");
      if (!d.rulesAdded && !d.rulesMissing) return d.foreign.length ? "" : t("firewall.drift_other");
      return t("firewall.drift_rules", { added: d.rulesAdded, missing: d.rulesMissing });
    },
    statusBadge(s) {
      if (s === "ok") return "badge-success";
      if (s === "failed") return "badge-warning";
      return "badge-neutral";
    },
  },
  template: `
    <div class="page-header">
      <h1>{{ t('firewall.title') }}</h1>
      <div style="display: flex; gap: var(--space-3); align-items: center">
        <button class="btn btn-ghost btn-sm" :disabled="loading" @click="load">{{ t('firewall.reload_btn') }}</button>
        <button class="btn btn-primary btn-sm" :disabled="resyncing" @click="resync">
          {{ resyncing ? t('firewall.resyncing') : t('firewall.resync_btn') }}
        </button>
      </div>
    </div>

    <div v-if="error" class="error-banner">{{ error }}</div>
    <div v-if="data && data.dryRun" class="callout callout-warning" style="margin-bottom: var(--space-4)">
      <div>{{ t('firewall.dry_run_banner') }} <router-link :to="{ path: '/settings', query: { tab: 'access' } }" style="color:inherit;text-decoration:underline">{{ t('firewall.dry_run_link') }}</router-link></div>
    </div>
    <div v-if="resyncInfo" class="callout callout-info"><div>{{ resyncInfo }}</div></div>
    <div v-if="data && data.foreignForward && data.foreignForward.chains.length" class="callout callout-warning" style="margin-bottom: var(--space-4)">
      <div>
        <strong>{{ t('firewall.foreign_title') }}</strong>
        <div style="margin-top: var(--space-2)">{{ t('firewall.foreign_body') }}</div>
        <ul style="margin: var(--space-2) 0 0 var(--space-4)">
          <li v-for="c in data.foreignForward.chains" :key="c.family + c.table + c.name">
            <span style="font-family: var(--font-mono)">{{ c.family }} {{ c.table }} {{ c.name }}</span>
            ({{ t('firewall.foreign_kind_' + c.kind) }})
          </li>
        </ul>
        <div v-if="data.foreignForward.ufwHints.length" style="margin-top: var(--space-2)">
          {{ t('firewall.foreign_ufw_hint') }}
          <div v-for="h in data.foreignForward.ufwHints" :key="h" style="font-family: var(--font-mono); font-size: var(--text-xs)">{{ h }}</div>
        </div>
      </div>
    </div>
    <div v-else-if="data && data.foreignForward && !data.foreignForward.checked && data.status === 'ok'" class="callout callout-info" style="margin-bottom: var(--space-4)">
      <div>{{ t('firewall.foreign_unchecked') }}</div>
      <a href="https://github.com/chriscohnen/islandr/blob/main/docs/install.md" target="_blank" rel="noopener" style="display: inline-block; margin-top: var(--space-2)">{{ t('firewall.foreign_unchecked_link') }}</a>
    </div>

    <div v-if="data && data.drift && data.drift.state === 'changed'" class="callout callout-warning" style="margin-bottom: var(--space-4)">
      <div>
        <strong>{{ t('firewall.drift_title') }}</strong>
        {{ driftText(data.drift) }}
        <div v-if="data.drift.foreign.length" style="margin-top: var(--space-2)">
          {{ t('firewall.drift_foreign') }}
          <div v-for="f in data.drift.foreign" :key="f" style="font-family: var(--font-mono); font-size: var(--text-xs)">{{ deleteCommand(f) }}</div>
        </div>
        <div style="margin-top: var(--space-2)">{{ t('firewall.drift_body') }} <span style="font-family: var(--font-mono)">sudo nft list table inet islandr</span></div>
      </div>
    </div>

    <div v-if="loading && !data" class="muted">{{ t('common.loading') }}</div>

    <div v-else-if="data">
      <div class="card card-pad" style="margin-bottom: var(--space-5)">
        <div style="display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: var(--space-4)">
          <div>
            <div class="section-label" style="color: var(--fg3); margin-bottom: var(--space-2)">{{ t('firewall.status') }}</div>
            <div>
              <span v-if="data.applying" class="badge badge-info" role="status">{{ t('firewall.status_applying') }}</span>
              <span v-else :class="['badge', statusBadge(data.status)]">{{ statusLabel(data.status) }}</span>
            </div>
            <div v-if="data.applying" style="margin-top: var(--space-2); font-size: var(--text-xs); color: var(--fg3)">{{ t('firewall.applying_hint') }}</div>
          </div>
          <div>
            <div class="section-label" style="color: var(--fg3); margin-bottom: var(--space-2)">{{ t('firewall.rules') }}</div>
            <div style="font-family: var(--font-mono); font-size: var(--text-xl); font-weight: 600">{{ data.ruleCount }}</div>
          </div>
          <div>
            <div class="section-label" style="color: var(--fg3); margin-bottom: var(--space-2)">{{ t('firewall.last_ok') }}</div>
            <div class="muted" style="font-family: var(--font-sans); text-transform: none; letter-spacing: 0; font-size: var(--text-sm); color: var(--fg1)">
              <span v-if="data.lastOkAt" :title="formatDate(data.lastOkAt)">{{ relativeTime(data.lastOkAt) }}</span>
              <span v-else>—</span>
            </div>
          </div>
          <div>
            <div class="section-label" style="color: var(--fg3); margin-bottom: var(--space-2)">{{ t('firewall.last_try') }}</div>
            <div class="muted" style="font-family: var(--font-sans); text-transform: none; letter-spacing: 0; font-size: var(--text-sm); color: var(--fg1)">
              <span v-if="data.lastAttemptAt" :title="formatDate(data.lastAttemptAt)">{{ relativeTime(data.lastAttemptAt) }}</span>
              <span v-else>—</span>
            </div>
          </div>
          <div v-if="data.drift">
            <div class="section-label" style="color: var(--fg3); margin-bottom: var(--space-2)">{{ t('firewall.drift') }}</div>
            <div><span :class="['badge', driftBadge(data.drift.state)]">{{ t('firewall.drift_' + data.drift.state) }}</span></div>
            <div v-if="data.drift.checkedAt" :title="formatDate(data.drift.checkedAt)" style="margin-top: var(--space-2); font-size: var(--text-xs); color: var(--fg3)">{{ t('firewall.drift_checked', { time: relativeTime(data.drift.checkedAt) }) }}</div>
          </div>
        </div>
      </div>

      <div v-if="data.stderr" class="callout callout-warning">
        <div>
          <strong>{{ t('firewall.nft_fail') }}</strong>
          {{ t('firewall.nft_desc') }}
          <pre class="conf-block" style="margin-top: var(--space-2); max-height: 200px">{{ data.stderr }}</pre>
        </div>
      </div>

      <div class="card card-pad">
        <div style="display: flex; justify-content: space-between; align-items: baseline; margin-bottom: var(--space-3)">
          <h2 style="font-size: var(--text-md); margin: 0">{{ t('firewall.ruleset') }}</h2>
          <div class="muted" style="font-family: var(--font-sans); text-transform: none; letter-spacing: 0; font-size: var(--text-sm)">
            {{ t('firewall.ruleset_desc') }}
          </div>
        </div>
        <pre class="conf-block" v-if="data.rulesetText" style="max-height: max(600px, calc(100vh - 400px))">{{ data.rulesetText }}</pre>
        <div v-else class="muted" style="font-family: var(--font-sans); text-transform: none; letter-spacing: 0; font-size: var(--text-sm)">
          {{ t('firewall.ruleset_empty') }}
        </div>
      </div>
    </div>
  `,
});
