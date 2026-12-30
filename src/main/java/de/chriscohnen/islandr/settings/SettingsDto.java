package de.chriscohnen.islandr.settings;

import de.chriscohnen.islandr.validation.ValidAssignableSubnet;
import de.chriscohnen.islandr.validation.ValidCidr;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;

public final class SettingsDto {

    public record Response(
            String wgSubnet,
            String wgSubnet6,
            String wgServerPublicKey,
            String wgServerEndpoint,
            String wgClientAllowedIps,
            String wgClientDns,
            String privateKeyRetention,
            boolean gravatarEnabled,
            boolean oidcAutoProvision,
            boolean firewallDryRun,
            boolean selfServicePeerCreation,
            // peer-self-share: opt-in (default off) — see Settings.java for why.
            boolean peerSelfShareEnabled,
            // settings-edge-hubs-toggle: hides the whole edge-hub concept when
            // off, which is the default — see Settings.java for why it is a
            // stored flag and not a row count.
            boolean edgeHubsEnabled,
            Integer wgMtu,
            boolean wgIncludeMtuInConf,
            int wgPersistentKeepalive,
            String nominatimUrl,
            Double hubLat,
            Double hubLon,
            String hubLocationLabel,
            boolean ironRdpEnabled,
            int activityRetentionDays,
            // Resource-name DNS resolver (ADR-0023).
            boolean dnsResolverEnabled,
            String dnsResolverZone,
            // An extra name the resolver answers for the hub itself, next to
            // the fixed hub.<zone> record. May sit outside the managed zone.
            String dnsHubAlias,
            // Where the resolver forwards non-zone queries — independent of
            // wgClientDns, see Settings.java for why.
            String dnsResolverUpstream,
            // dns-resolve-all-resources-option: resolve every named resource
            // regardless of per-peer grants — see Settings.java for why.
            boolean dnsResolveAllResourcesAndPeers,
            Instant updatedAt,
            String updatedBy,
            boolean setupComplete,
            String version,
            boolean encryptionKeyConfigured,
            boolean googleWsConfigured,
            String googleWsImpersonationEmail,
            String wgInterface,
            // "none" (dummy placeholder cert in effect) | "managed" | "referenced" | "acme" — ADR-0015/0019
            String tlsMode,
            // Parsed from the current certificate's notAfter; null when the dummy
            // placeholder is in effect (it has a 20-year validity, not a rotation concern).
            Instant tlsCertExpiresAt,
            // Domain/SAN/validity detail on the installed certificate — null in "none" mode.
            de.chriscohnen.islandr.tls.TlsService.CertInfo tlsCertInfo,
            // ACME status (ADR-0019) — populated regardless of tlsMode, so the UI can
            // still show "last attempt" after a failed enable that never flipped the mode.
            String acmeDomain,
            Instant acmeLastAttemptAt,
            Instant acmeLastRenewalAt,
            String acmeLastError,
            // "http-01" (default) | "dns-01" — ADR-0020.
            String acmeChallengeType,
            // "cloudflare" | "manual" — only meaningful when acmeChallengeType is dns-01.
            // Never exposes the API token itself.
            String acmeDnsProvider,
            // Where the check record is written when the standard name is a CNAME
            // into another zone; null = the standard name.
            String acmeDnsChallengeName,
            // Non-null while a "manual" dns-01 challenge is awaiting the admin adding
            // this TXT record and clicking "Continue".
            String acmeDnsPendingRecordName,
            String acmeDnsPendingRecordValue,
            // Pending Origin-Certificate CSR (#42) — non-null while an admin-generated
            // key+CSR is awaiting a matching signed certificate upload.
            String pendingCsrPem,
            Instant pendingCsrCreatedAt,
            // Explicit full/split tunnel setting (#33, ADR-0017, F-22).
            String tunnelMode,
            String allowedIpsMode,
            String splitSupernet,
            // Server-computed preview of the literal AllowedIPs string that will be
            // written into new client configs. Computed with includeDns=true (the
            // common case) — a peer with includeDns=false simply omits the DNS
            // host-route fix-up baked into this preview.
            String computedAllowedIpsPreview,
            // Opt-out for the external automation API facade (issue #15, ADR-0026).
            boolean externalApiEnabled,
            // Which addresses may speak for a client through a forwarded header,
            // and which header that is (issue #80). Empty = nobody may.
            String trustedProxies,
            String clientIpHeader,
            // What /etc/default/islandr names, if anything. Only relevant while
            // trustedProxies is empty: that is exactly when the environment
            // applies again on the next restart, so the console has to say so
            // rather than let a reboot silently re-trust an address.
            String trustedProxiesSeed,
            // Self-signed certificate state (the no-domain case). The
            // fingerprint is what turns "accept this warning" into a check the
            // admin can actually perform.
            String tlsFingerprint,
            boolean tlsNamesOutOfDate,
            String hubCertNames,
            // egress-via-hub (1.4.0): the stored override (null = detect) and
            // what detection finds right now, so the form can show both.
            String wanInterface,
            String wanInterfaceDetected,
            // resource-links-by-name (1.4.0)
            boolean portalLinksUseDnsName,
            // audit-retention: days to keep audit entries, 0 = forever
            int auditRetentionDays,
            // psk-default-on: the default for new devices, and how many active ones lack a key
            boolean pskByDefault,
            long peersWithoutPsk,
            // BR-054: false where the "pause firewall writes" switch has no effect (host proxy)
            boolean firewallPauseSupported
    ) {
        public static Response from(Settings s, String version, boolean encryptionKeyConfigured, String wgInterface,
                                     Instant tlsCertExpiresAt, de.chriscohnen.islandr.tls.TlsService.CertInfo tlsCertInfo,
                                     String trustedProxiesSeed,
                                     String tlsFingerprint, boolean tlsNamesOutOfDate,
                                     String hubCertNames, String wanInterfaceDetected,
                                     boolean firewallPauseSupported) {
            return new Response(
                    s.wgSubnet, s.wgSubnet6,
                    s.wgServerPublicKey, s.wgServerEndpoint,
                    s.wgClientAllowedIps, s.wgClientDns, s.privateKeyRetention,
                    s.gravatarEnabled, s.oidcAutoProvision, s.firewallDryRun,
                    s.selfServicePeerCreation, s.peerSelfShareEnabled, s.edgeHubsEnabled,
                    s.wgMtu, s.wgIncludeMtuInConf,
                    s.wgPersistentKeepalive,
                    s.nominatimUrl,
                    s.hubLat, s.hubLon, s.hubLocationLabel,
                    s.ironRdpEnabled,
                    s.activityRetentionDays,
                    s.dnsResolverEnabled,
                    s.dnsResolverZone,
                    s.dnsHubAlias,
                    s.dnsResolverUpstream,
                    s.dnsResolveAllResourcesAndPeers,
                    s.updatedAt, s.updatedBy,
                    !s.wgServerPublicKey.startsWith("PLACEHOLDER"),
                    version,
                    encryptionKeyConfigured,
                    s.googleWsServiceAccountJson != null && !s.googleWsServiceAccountJson.isBlank(),
                    s.googleWsImpersonationEmail,
                    wgInterface,
                    s.tlsMode,
                    tlsCertExpiresAt,
                    tlsCertInfo,
                    s.acmeDomain,
                    s.acmeLastAttemptAt,
                    s.acmeLastRenewalAt,
                    s.acmeLastError,
                    s.acmeChallengeType,
                    s.acmeDnsProvider,
                    s.acmeDnsChallengeName,
                    s.acmeDnsPendingRecordName,
                    s.acmeDnsPendingRecordValue,
                    s.pendingCsrPem,
                    s.pendingCsrCreatedAt,
                    s.tunnelMode,
                    s.allowedIpsMode,
                    s.splitSupernet,
                    de.chriscohnen.islandr.peer.AllowedIpsCalculator.compute(
                            s.tunnelMode, s.allowedIpsMode, s.wgClientAllowedIps,
                            s.wgSubnet, s.wgSubnet6, s.splitSupernet,
                            de.chriscohnen.islandr.acl.Site.clientRoutedCidrs(),
                            s.effectiveClientDns(), true),
                    s.externalApiEnabled,
                    s.trustedProxies,
                    s.clientIpHeader,
                    trustedProxiesSeed,
                    tlsFingerprint, tlsNamesOutOfDate, hubCertNames,
                    s.wanInterface, wanInterfaceDetected,
                    s.portalLinksUseDnsName,
                    s.auditRetentionDays,
                    s.pskByDefault,
                    de.chriscohnen.islandr.peer.Peer.count(
                            "enabled = true and (presharedKey is null or presharedKey = '')"),
                    firewallPauseSupported);
        }
    }

    /** Live, unsaved preview of the computed client {@code AllowedIPs} string —
     *  see {@code SettingsResource#allowedIpsPreview}. {@code sitesOutsideSupernetCount}
     *  is the number of enabled-gateway sites individually listed because
     *  {@code splitSupernet} doesn't cover them (0 outside SPLIT+AUTO, or when no
     *  supernet is configured — in that last case every site is individually listed,
     *  which is expected, not a gap to flag). {@code supernetWide} and
     *  {@code supernetNarrow} are suggested supernets for the internal networks
     *  (null when there are none, or when narrow would equal wide). */
    public record AllowedIpsPreview(String preview, int sitesOutsideSupernetCount,
                                    String supernetWide, String supernetNarrow) {}

    /** A random VPN subnet for a new install, with the hub's address in it and how many
     *  peers it holds — see {@code SettingsResource#subnetSuggestion}. */
    public record SubnetSuggestion(String cidr, String hubAddress, long capacity) {}

    /** Managed-mode certificate upload — PEM-encoded X.509 cert + private key. */
    // Single combined PEM paste — certificate(s) and private key in either order.
    // de.chriscohnen.islandr.tls.TlsService#splitPemBundle does the splitting.
    public record TlsRequest(
            @NotBlank String pem
    ) {}

    /** Enables ACME mode (ADR-0019/0020) for the given domain. With the default
     *  http-01 challenge, this domain must already resolve (DNS) to this hub's
     *  public IP and have port 80 reachable from the internet, or validation
     *  will fail. challengeType/dnsProvider/dnsApiToken are all optional —
     *  omitted or blank means "keep whatever's already configured" (see
     *  {@code SettingsService#enableAcme}). dnsChallengeName is kept when
     *  omitted, too, but blank clears it: "no delegation" must be sayable. */
    public record AcmeRequest(
            @NotBlank String domain,
            String challengeType,
            String dnsProvider,
            String dnsApiToken,
            String dnsChallengeName
    ) {}

    /** Generates a private key + CSR for the Origin Server Certificate tab (#42). */
    public record CsrRequest(
            @NotBlank String domain
    ) {}

    /** A blank {@code serviceAccountJson} keeps the stored one, which the page never gets to see. */
    public record GoogleWorkspaceRequest(
            String serviceAccountJson,
            String impersonationEmail
    ) {}

    public record UpdateRequest(
            // One of the two subnets is required (BR-049, SettingsService#requireTunnelSubnet).
            // Here null means "leave alone", so a request that does not name the IPv4 subnet
            // cannot switch the hub's IPv4 off; an empty string does.
            @ValidCidr @ValidAssignableSubnet
            String wgSubnet,

            // null/blank = no IPv6 in the tunnel
            @ValidCidr @ValidAssignableSubnet
            String wgSubnet6,

            @NotBlank String wgServerPublicKey,
            @NotBlank String wgServerEndpoint,

            // optional — required only when allowedIpsMode=MANUAL (enforced in
            // SettingsService#update); ignored entirely when allowedIpsMode=AUTO
            String wgClientAllowedIps,

            // optional — empty / null both mean "no DNS line in client conf"
            String wgClientDns,

            @NotBlank
            @Pattern(regexp = "^(never|plaintext|encrypted)$",
                    message = "must be one of: never, plaintext, encrypted")
            String privateKeyRetention,

            // optional — defaults to false (privacy-first; sends md5(email) to gravatar.com)
            boolean gravatarEnabled,

            // optional — defaults to true; set false to require manual user creation before OIDC login
            boolean oidcAutoProvision,

            // optional — when true, WG and nftables adapters run in mock mode at runtime
            boolean firewallDryRun,

            // optional — when false, POST /api/v1/peers/mine returns 403
            boolean selfServicePeerCreation,

            // optional — defaults to false; when true, a self-service user may
            // share one of their own peer's ports with a single named colleague
            // (peer-self-share)
            boolean peerSelfShareEnabled,

            // optional — null means not set; stored from probe auto-save or manual entry
            Integer wgMtu,

            // optional — when true, MTU = <wgMtu> is written into client .conf files
            boolean wgIncludeMtuInConf,

            // global default PersistentKeepalive (seconds) for client .conf files.
            // 0 = no keepalive line; 1..65535 = interval. Defaults to 25 when omitted.
            @Min(0) @Max(65535) Integer wgPersistentKeepalive,

            // optional — base URL of a Nominatim instance; null/blank = geocoding disabled
            String nominatimUrl,

            // optional — hub location for topology map
            Double hubLat,
            Double hubLon,
            String hubLocationLabel,

            // optional — enable IronRDP browser-based RDP proxy (global toggle)
            boolean ironRdpEnabled,

            // optional — days to keep peer_daily_activity rows for the dashboard
            // heatmap (#32) before the cleanup job prunes them; null/0 keeps the
            // 180-day default.
            @Min(0) @Max(3650) Integer activityRetentionDays,

            // optional — "FULL" or "SPLIT"; defaults to "SPLIT" when omitted
            // (SettingsService#update applies the default).
            @Pattern(regexp = "^(FULL|SPLIT)$", message = "must be FULL or SPLIT")
            String tunnelMode,

            // optional — "AUTO" or "MANUAL"; defaults to "MANUAL" when omitted, so
            // an upgrade never silently switches an existing free-text
            // wgClientAllowedIps value into computed mode.
            @Pattern(regexp = "^(AUTO|MANUAL)$", message = "must be AUTO or MANUAL")
            String allowedIpsMode,

            // optional — admin-declared CIDR sized to cover current and future site
            // networks. Only meaningful when tunnelMode=SPLIT and allowedIpsMode=AUTO.
            @ValidCidr
            String splitSupernet,

            // optional — opt-in for the resource-name DNS resolver (ADR-0023).
            // Persisted intent only; the resolver service itself is a later addition.
            boolean dnsResolverEnabled,

            // optional — base domain for the managed zone, e.g. "islandr.internal".
            // Blank while enabling defaults to "islandr.internal" (SettingsService).
            @Pattern(regexp = "^$|^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(\\.[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*$",
                    message = "must be a valid domain name")
            String dnsResolverZone,

            // optional — an extra name for the hub itself. Deliberately allowed
            // outside the managed zone, so an installation can keep using the
            // name it already has for the console.
            @Pattern(regexp = "^$|^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(\\.[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*$",
                    message = "must be a valid domain name")
            String dnsHubAlias,

            // optional — where the resolver forwards non-zone queries. Blank →
            // DnsQueryHandler falls back to a hardcoded default (1.1.1.1, 8.8.8.8).
            // Independent of wgClientDns — see Settings.java.
            String dnsResolverUpstream,

            // dns-resolve-all-resources-option. When true, every named
            // resource resolves regardless of per-peer grants (reachability
            // itself is unaffected — the firewall rules still decide that).
            // Stored default is true (opt-out) for a fresh/migrated row —
            // same as every other boolean here, a PUT that omits this field
            // writes false, not "leave unchanged"; the admin form always
            // sends the full state, so this only matters to an external
            // caller constructing a partial request by hand.
            boolean dnsResolveAllResourcesAndPeers,

            // optional — null means "leave unchanged" (SettingsService), so a
            // PUT that doesn't know about this field (an older test, a
            // hand-written script) never silently disables it. Set explicitly
            // false to turn off the external automation API facade entirely
            // (issue #15, ADR-0026), regardless of any existing API key.
            Boolean externalApiEnabled,

            // Which addresses may speak for a client through a forwarded header
            // (issue #80). Null means "leave unchanged"; an empty string is a
            // deliberate "nobody may", which is also the default. Validated in
            // SettingsService so a bad entry is named rather than silently
            // dropped on a request path later.
            String trustedProxies,

            // The header carrying the client address. Null = leave unchanged,
            // empty = back to the X-Forwarded-For default.
            @Pattern(regexp = "^$|^[A-Za-z0-9-]{1,64}$",
                    message = "clientIpHeader must be a header name (letters, digits, hyphens)")
            String clientIpHeader
    ) {}

    /** Body of {@code PUT /api/v1/settings/edge-hubs} — its own endpoint for
     *  the same reason {@code /tls} and {@code /acme} have theirs: a feature
     *  switch should not require sending the whole WireGuard configuration
     *  back. */
    public record EdgeHubsToggleRequest(boolean edgeHubsEnabled) {}

    /** egress-via-hub: the WAN interface override. Null or blank = detect. */
    public record WanInterfaceRequest(
            @jakarta.validation.constraints.Pattern(regexp = "^$|^[A-Za-z0-9_.-]{1,15}$",
                    message = "an interface name has 1-15 letters, digits, '_', '.' or '-'")
            String wanInterface
    ) {}

    /** psk-default-on: body of {@code PUT /api/v1/settings/psk-default}. */
    public record PskDefaultRequest(boolean pskByDefault) {}

    /** audit-retention: body of {@code PUT /api/v1/settings/audit-retention}. 0 = keep forever, else 30 or more. */
    public record AuditRetentionRequest(
            @jakarta.validation.constraints.Min(0) @jakarta.validation.constraints.Max(3650) Integer days,
            // true = the admin has seen how many entries go at once and agreed
            Boolean confirm) {}

    /** resource-links-by-name: body of {@code PUT /api/v1/settings/portal-links}. */
    public record PortalLinksRequest(boolean portalLinksUseDnsName) {}

    private SettingsDto() {}
}
