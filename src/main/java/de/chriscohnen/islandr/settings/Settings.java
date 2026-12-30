package de.chriscohnen.islandr.settings;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Singleton — exactly one row, {@code id = 1}, enforced by the DB CHECK.
 * Loaded by {@link SettingsService}, never via direct queries from outside that class.
 * See <a href="../../../../../../../docs/adr/0008-runtime-settings-in-db.md">ADR-0008</a>.
 */
@Entity
@Table(name = "settings")
public class Settings extends PanacheEntityBase {

    public static final int SINGLETON_ID = 1;

    @Id
    @Column(name = "id", nullable = false)
    public int id = SINGLETON_ID;

    /** The tunnel's IPv4 subnet; null on a hub whose tunnel carries IPv6 only. One of the two
     *  subnets is always set (BR-049, checked on save and on import). */
    @Column(name = "wg_subnet", length = 50)
    public String wgSubnet;

    /** The tunnel's IPv6 subnet (e.g. {@code fd11::/64}); null on a hub that carries IPv4 only. */
    @Column(name = "wg_subnet6", length = 50)
    public String wgSubnet6;

    @Column(name = "wg_server_public_key", nullable = false, length = 44)
    public String wgServerPublicKey;

    @Column(name = "wg_server_endpoint", nullable = false, length = 255)
    public String wgServerEndpoint;

    @Column(name = "wg_client_allowed_ips", nullable = false, columnDefinition = "TEXT")
    public String wgClientAllowedIps;

    @Column(name = "wg_client_dns", length = 255)
    public String wgClientDns;

    /**
     * Comma-separated CIDRs or bare addresses whose requests may speak for a
     * client through a forwarded header (issue #80). Null/blank = nobody may,
     * which is the default and the safe one: the header is something anyone
     * can send, so an unproxied hub cannot be fooled by one at all.
     *
     * <p>Deliberately separate from {@code quarkus.http.proxy.*}, which only
     * decides how redirect URIs are built. Getting a URL right and deciding
     * whom to ban are not the same question and do not deserve the same level
     * of trust.
     */
    @Column(name = "trusted_proxies", columnDefinition = "TEXT")
    public String trustedProxies;

    /** Which header carries the client address. Null = {@code X-Forwarded-For};
     *  behind Cloudflare, {@code CF-Connecting-IP} — one address rather than a
     *  chain, so a forged prefix cannot survive it. */
    @Column(name = "client_ip_header", length = 64)
    public String clientIpHeader;

    /** The header to read, with the default applied. */
    public String effectiveClientIpHeader() {
        return (clientIpHeader == null || clientIpHeader.isBlank())
                ? "X-Forwarded-For" : clientIpHeader.trim();
    }

    // Explicit full/split tunnel setting (#33, ADR-0017, F-22).
    // tunnelMode: "FULL" | "SPLIT". allowedIpsMode: "AUTO" (computed via
    // AllowedIpsCalculator) | "MANUAL" (wgClientAllowedIps used verbatim).
    // splitSupernet is only meaningful for SPLIT+AUTO — an admin-declared CIDR
    // sized for future site growth so new sites never invalidate a deployed
    // client config, as long as they land inside it. See
    // docs/superpowers/specs/2026-07-29-split-tunnel-allowed-ips-design.md.
    //
    // allowedIpsMode defaults to MANUAL on every install: upgrading never opts an
    // admin into AUTO mode, and an already-downloaded .conf file is never touched.
    // That guarantee does NOT extend to a peer config regenerated after the upgrade —
    // installs with sites behind enabled gateway peers relied on PeerService.renderConf
    // auto-appending each such site's CIDR, and this feature removes that auto-append
    // (MANUAL mode returns wgClientAllowedIps verbatim). Regenerating a .conf
    // post-upgrade on such an install will be missing those site routes; that is the
    // point of the feature, not an oversight in the default.
    @Column(name = "tunnel_mode", nullable = false, length = 10)
    public String tunnelMode = "SPLIT";

    @Column(name = "allowed_ips_mode", nullable = false, length = 10)
    public String allowedIpsMode = "MANUAL";

    @Column(name = "split_supernet", length = 50)
    public String splitSupernet;

    @Column(name = "private_key_retention", nullable = false, length = 20)
    public String privateKeyRetention;

    @Column(name = "updated_at", nullable = false)
    public Instant updatedAt;

    @Column(name = "updated_by", nullable = false, length = 255)
    public String updatedBy;

    @Column(name = "gravatar_enabled", nullable = false)
    public boolean gravatarEnabled = false;

    @Column(name = "oidc_auto_provision", columnDefinition = "INTEGER")
    public boolean oidcAutoProvision = true;

    // When true: WG and nftables adapters run in mock mode regardless of the
    // ISLANDR_WG_MODE / ISLANDR_NFT_MODE env vars. Lets admins pause firewall
    // writes at runtime without restarting the service.
    @Column(name = "firewall_dry_run", columnDefinition = "INTEGER")
    public boolean firewallDryRun = true;

    @Column(name = "self_service_peer_creation", columnDefinition = "INTEGER")
    public boolean selfServicePeerCreation = true;

    /**
     * Whether this installation uses edge hubs at all
     * (settings-edge-hubs-toggle). Default off: one hub is the normal case,
     * and for those installs every mention of an edge is noise — a menu entry
     * leading to an empty page, a selector with a single option.
     *
     * <p>A stored flag rather than "does any edge hub exist", because of the
     * order things happen in: with the menu hidden while none exist, nobody
     * could reach the page that creates the first one. Switching it off again
     * is refused while edge hubs are still configured.
     */
    @Column(name = "edge_hubs_enabled", nullable = false, columnDefinition = "INTEGER")
    public boolean edgeHubsEnabled = false;

    /** egress-via-hub: the hub's WAN interface for masquerading traffic to
     *  external sites. Null = detected from the default route. */
    @Column(name = "wan_interface", length = 15)
    public String wanInterface;

    /** resource-links-by-name: the portal links resources by DNS name instead
     *  of IP. Only takes effect while the resolver is on; a port can override. */
    @Column(name = "portal_links_use_dns_name", nullable = false, columnDefinition = "INTEGER")
    public boolean portalLinksUseDnsName = false;

    // peer-self-share: opt-in (default off), unlike selfServicePeerCreation —
    // this hands a non-admin user a way to open a firewall hole, even a
    // narrowly-scoped one (own tunnel address, one named colleague, port
    // >1024, always expires). An operator whose network mixes personal
    // devices and company data should not get that capability without
    // deciding to turn it on.
    @Column(name = "peer_self_share_enabled", nullable = false, columnDefinition = "INTEGER")
    public boolean peerSelfShareEnabled = false;

    // Opt-out for the external automation API (issue #15, ADR-0026). Default
    // true — the facade is already API-key-gated, so this is a further,
    // explicit hardening switch for operators who never intend to use it,
    // not a security-load-bearing default. When false, every
    // /api/external/v1/* route 404s regardless of a valid API key.
    @Column(name = "external_api_enabled", columnDefinition = "INTEGER")
    public boolean externalApiEnabled = true;

    @Column(name = "wg_mtu")
    public Integer wgMtu;

    @Column(name = "wg_include_mtu_in_conf", columnDefinition = "INTEGER")
    public boolean wgIncludeMtuInConf = false;

    // Global default PersistentKeepalive for client .conf files, in seconds.
    // The value is the switch: 0 = no keepalive line, 1..65535 = interval.
    // Default 25 preserves the value hardcoded before issue #28. A per-peer
    // override lives on Peer.persistentKeepalive.
    @Column(name = "wg_persistent_keepalive", nullable = false)
    public int wgPersistentKeepalive = 25;

    // Built-in TLS termination (ADR-0015). "none" (default) = serve HTTPS with the
    // baked-in dummy placeholder cert (src/main/resources/tls-dummy) until an admin
    // uploads real material. "managed" = tlsCertPem/tlsKeyPem hold the admin-supplied
    // certificate; the key is encrypted at rest when EncryptionService is configured
    // (same guarantee as the Google Workspace service-account secret). "referenced" =
    // tlsCertPath/tlsKeyPath point at a file pair islandr does not own or copy (an
    // operator's own ACME client, a CDN's origin-cert tooling).
    @Column(name = "tls_mode", nullable = false, length = 20)
    public String tlsMode = "none";

    @Column(name = "tls_cert_pem", columnDefinition = "TEXT")
    public String tlsCertPem;

    @Column(name = "tls_key_pem", columnDefinition = "TEXT")
    public String tlsKeyPem;

    @Column(name = "tls_cert_path", length = 512)
    public String tlsCertPath;

    @Column(name = "tls_key_path", length = 512)
    public String tlsKeyPath;

    // Origin Server Certificate CSR generation (#42): an admin can have islandr
    // generate a private key + PKCS#10 CSR instead of bringing their own, then
    // paste the CA-signed certificate back once it arrives — no need to paste
    // the private key again, islandr already has it. Cleared on a successful
    // certificate upload, on switching to ACME, or on a reset to the dummy cert.
    @Column(name = "pending_csr_pem", columnDefinition = "TEXT")
    public String pendingCsrPem;

    @Column(name = "pending_key_pem", columnDefinition = "TEXT")
    public String pendingKeyPem;

    @Column(name = "pending_csr_created_at")
    public java.time.Instant pendingCsrCreatedAt;

    // ACME auto-provisioning (ADR-0019). tlsMode="acme" reuses tlsCertPem/tlsKeyPem
    // above for the issued certificate (identical PEM-in-DB shape as "managed") --
    // these columns hold only the ACME-protocol state: which domain to request a
    // certificate for, the account keypair (encrypted at rest, same guarantee as
    // tlsKeyPem), the account URL ("kid") Let's Encrypt assigned on registration,
    // and status fields the Settings UI surfaces (last attempt/renewal/error).
    @Column(name = "acme_domain", length = 255)
    public String acmeDomain;

    @Column(name = "acme_account_key_pem", columnDefinition = "TEXT")
    public String acmeAccountKeyPem;

    // Public half of the account keypair (X.509 SubjectPublicKeyInfo DER, base64) --
    // stored so the JWK/thumbprint needed on every ACME request is a plain
    // KeyFactory round-trip, not re-derived from the private key.
    @Column(name = "acme_account_pub_key", length = 200)
    public String acmeAccountPubKey;

    @Column(name = "acme_account_url", length = 512)
    public String acmeAccountUrl;

    @Column(name = "acme_last_attempt_at")
    public Instant acmeLastAttemptAt;

    @Column(name = "acme_last_renewal_at")
    public Instant acmeLastRenewalAt;

    @Column(name = "acme_last_error", columnDefinition = "TEXT")
    public String acmeLastError;

    // DNS-01 challenge support (ADR-0020) — an alternative to HTTP-01 for hubs
    // that don't want port 80 reachable. "http-01" (default) | "dns-01".
    @Column(name = "acme_challenge_type", nullable = false, length = 20)
    public String acmeChallengeType = "http-01";

    // Which DnsProvider implementation to use — "cloudflare" only in v1.
    @Column(name = "acme_dns_provider", length = 50)
    public String acmeDnsProvider;

    // API token for acmeDnsProvider, encrypted at rest (same guarantee as tlsKeyPem).
    @Column(name = "acme_dns_api_token", columnDefinition = "TEXT")
    public String acmeDnsApiToken;

    // Name the provider writes the check record under when the admin has made
    // _acme-challenge.<acmeDomain> a CNAME into another zone; null = that
    // standard name itself. Lets acmeDnsApiToken be limited to a zone that
    // holds nothing else (R-167).
    @Column(name = "acme_dns_challenge_name", length = 253)
    public String acmeDnsChallengeName;

    // "manual" provider (no API automation) pending state — the TXT record to
    // show the admin, and the ACME order/authz/challenge/finalize URLs needed
    // to resume once they've added it and click "Continue". Non-null
    // acmeDnsPendingRecordValue is the signal that a manual DNS-01 challenge
    // is awaiting completion.
    @Column(name = "acme_dns_pending_record_name", length = 255)
    public String acmeDnsPendingRecordName;

    @Column(name = "acme_dns_pending_record_value", length = 255)
    public String acmeDnsPendingRecordValue;

    @Column(name = "acme_dns_pending_order_url", length = 512)
    public String acmeDnsPendingOrderUrl;

    @Column(name = "acme_dns_pending_authz_url", length = 512)
    public String acmeDnsPendingAuthzUrl;

    @Column(name = "acme_dns_pending_challenge_url", length = 512)
    public String acmeDnsPendingChallengeUrl;

    @Column(name = "acme_dns_pending_finalize_url", length = 512)
    public String acmeDnsPendingFinalizeUrl;

    // Optional Nominatim base URL for address geocoding in the Sites view.
    // Empty / null = geocoding disabled. No external calls are made without
    // an explicit admin-configured URL.
    @Column(name = "nominatim_url", length = 255)
    public String nominatimUrl;

    // Google Workspace Directory import (V31).
    // serviceAccountJson = full JSON key file from Google Cloud Console.
    // impersonationEmail = a Workspace admin account the SA impersonates.
    // Both null = import feature disabled.
    @Column(name = "google_ws_service_account_json", columnDefinition = "TEXT")
    public String googleWsServiceAccountJson;

    @Column(name = "google_ws_impersonation_email", length = 255)
    public String googleWsImpersonationEmail;

    // Hub location for topology map (future). All three fields are optional.
    @Column(name = "hub_lat")
    public Double hubLat;

    @Column(name = "hub_lon")
    public Double hubLon;

    @Column(name = "hub_location_label", length = 255)
    public String hubLocationLabel;

    @Column(name = "iron_rdp_enabled", nullable = false, columnDefinition = "INTEGER")
    public boolean ironRdpEnabled = false;

    // How long peer_daily_activity rows are kept before the cleanup job prunes
    // them (#32, the dashboard's connection activity heatmap). Default matches
    // the value proposed in the issue.
    @Column(name = "activity_retention_days", nullable = false)
    public int activityRetentionDays = 180;

    // psk-default-on: whether a new device gets its own pre-shared key when the
    // request does not say. On by default; an explicit choice per device wins.
    @Column(name = "psk_by_default", nullable = false, columnDefinition = "INTEGER")
    public boolean pskByDefault = true;

    // audit-retention: audit entries older than this many days are removed by a
    // daily job. 0 = keep forever. There is no other way to delete an entry.
    @Column(name = "audit_retention_days", nullable = false)
    public int auditRetentionDays = 0;

    // Opt-in for the resource-name DNS resolver (ADR-0023). When true,
    // DnsResolverService binds a listener on the hub's own tunnel IP, and
    // PeerService.renderConf injects that same IP as every peer's primary
    // DNS server, ahead of whatever's in wgClientDns (see effectiveClientDns)
    // — wgClientDns itself keeps meaning exactly what it always has (written
    // into the client .conf verbatim, split-DNS syntax and all); it is never
    // repurposed. Where the resolver forwards non-zone queries is a fully
    // separate concern — see dnsResolverUpstream below.
    @Column(name = "dns_resolver_enabled", nullable = false, columnDefinition = "INTEGER")
    public boolean dnsResolverEnabled = false;

    // Base domain for the managed zone, e.g. "islandr.internal" — resources
    // resolve as <resource-slug>.<network-slug>.<dnsResolverZone>. Defaulted by
    // SettingsService when enabling without an explicit value.
    @Column(name = "dns_resolver_zone", length = 255)
    public String dnsResolverZone;

    // Where the resolver forwards queries outside the managed zone — its own
    // server-side concern, deliberately independent of wgClientDns (which is
    // what the *client* writes into its DNS line, e.g. split-DNS "~domain"
    // tokens that mean nothing as a forward target). Comma-separated IPs,
    // same free-text convention as wgClientDns. Blank → DnsQueryHandler falls
    // back to a hardcoded default (1.1.1.1, 8.8.8.8), never silently drops
    // every non-zone query.
    @Column(name = "dns_resolver_upstream", length = 255)
    public String dnsResolverUpstream;

    /**
     * An extra name the resolver answers for the hub itself, next to the fixed
     * {@code hub.<zone>} record. Optional, empty by default, and deliberately
     * allowed to sit outside the managed zone: the point is to answer the name
     * an admin already uses for the console, so reaching it does not depend on
     * an upstream resolver being available.
     */
    @Column(name = "dns_hub_alias", length = 253)
    public String dnsHubAlias;

    // dns-resolve-all-resources-option: waives the per-peer grant check
    // (AclService#canReachNow) that normally gates whether a resource's name
    // resolves at all. A DNS answer only hands out an address, it grants
    // nothing by itself — reaching it still needs an actual forward rule,
    // same reasoning DnsQueryHandler#resolveHub already applies
    // unconditionally; this setting extends that same leniency to every
    // named resource at once, instead of one name at a time.
    //
    // Opt-out (default true), not opt-in: the admin already has to
    // explicitly turn the resolver itself on (dnsResolverEnabled) before any
    // of this applies, and the grant-gated alternative is more surprising
    // for a non-technical user to hit ("why can't I even look this name up")
    // than the privacy cost of a resolvable name is to most deployments.
    //
    // Named "...AndPeers": peer-dns-name-gated-by-self-share (pending, see
    // loop/TASK.md) will make peer-name resolution grant-gated the same way
    // resource names already are here, and this setting is meant to waive
    // that check too once it exists — named for its intended final scope up
    // front rather than renaming it again later.
    @Column(name = "dns_resolve_all_resources_and_peers", nullable = false, columnDefinition = "INTEGER")
    public boolean dnsResolveAllResourcesAndPeers = true;

    public boolean isPlaintextRetention() {
        return "plaintext".equalsIgnoreCase(privateKeyRetention);
    }

    public boolean isEncryptedRetention() {
        return "encrypted".equalsIgnoreCase(privateKeyRetention);
    }

    /** What actually belongs in a client's {@code DNS =} line (ADR-0023).
     *  Resolver off → {@code wgClientDns} verbatim, exactly as before this
     *  feature existed. Resolver on → the hub's own tunnel IP first (the only
     *  way a peer can reach the resolver at all), with whatever's in
     *  {@code wgClientDns} kept after it as a fallback — same free-text/
     *  split-DNS syntax as always. Used by both the real {@code .conf}
     *  generation ({@code PeerService.renderConf}) and the Settings UI's
     *  live AllowedIPs preview, so the two never disagree.
     *
     *  <p><b>Deliberately does not inject a {@code ~zone} routing-domain
     *  token here</b>, despite that being wg-quick(8)'s real split-DNS
     *  syntax and the one thing that would make a domain-aware client OS
     *  route the managed zone here instead of treating this entry as merely
     *  interface-scoped on a split-tunnel setup: the official cross-platform
     *  WireGuard apps (confirmed on macOS) validate the {@code DNS =} line as
     *  a plain IP list and flat-out refuse to save a config containing a
     *  non-IP token — auto-injecting one server-side, for every peer
     *  regardless of which client they actually use, would silently break
     *  import for exactly the client platform most peers are on. The
     *  `~domain` convention only actually works for genuine wg-quick/Linux
     *  clients, so it stays admin-opt-in via {@code wgClientDns} (as it
     *  always was), never auto-added here. */
    public String effectiveClientDns() {
        return effectiveClientDns(true, true);
    }

    /** The same line for one device. Without an IPv4 address it cannot reach the hub's IPv4 one, so
     *  it is given the IPv6 one, also where an admin typed the IPv4 one into the field (BR-050). */
    public String effectiveClientDns(boolean deviceHasIpv4, boolean deviceHasIpv6) {
        if (!dnsResolverEnabled) return wgClientDns;
        String hub4 = hubIp4(), hub6 = hubIp6();
        // No usable subnet shouldn't be possible (it's validated on save) but conf
        // generation must never throw over it — fall back to the field.
        String hubIp = deviceHasIpv4 && hub4 != null ? hub4 : deviceHasIpv6 ? hub6 : null;
        if (hubIp == null) return wgClientDns;
        if (wgClientDns == null || wgClientDns.isBlank()) return hubIp;
        String[] typed = wgClientDns.trim().split("[,\\s]+");
        if (hubIp.equals(hub4)) {
            // An admin who already typed the hub's address into the DNS field (as the split-tunnel hint
            // asks them to) must not get it twice: "10.8.0.1, 10.8.0.1, corp.example".
            return java.util.Arrays.asList(typed).contains(hubIp) ? wgClientDns : hubIp + ", " + wgClientDns;
        }
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(hubIp),
                        java.util.Arrays.stream(typed).filter(x -> !x.equals(hub4)
                                && !hubIp.equals(de.chriscohnen.islandr.peer.IpSubnet.canonicalAddress(x))))
                .collect(java.util.stream.Collectors.joining(", "));
    }

    /** The subnets the tunnel carries, IPv4 first; at least one (BR-049). */
    public java.util.List<String> tunnelSubnets() {
        return java.util.stream.Stream.of(wgSubnet, wgSubnet6).filter(x -> x != null && !x.isBlank()).toList();
    }

    /** The hub's own IPv4 address in the tunnel (network + 1); null when it has no IPv4 subnet. */
    public String hubIp4() {
        return hubIp(wgSubnet);
    }

    /** The hub's own IPv6 address in the tunnel (network + 1); null when it has no IPv6 subnet. */
    public String hubIp6() {
        return hubIp(wgSubnet6);
    }

    private static String hubIp(String subnet) {
        if (subnet == null || subnet.isBlank()) return null;
        try {
            return de.chriscohnen.islandr.peer.IpSubnet.parse(subnet).networkAddress();
        } catch (RuntimeException e) {
            return null; // validated on save; a page or a configuration must not fail over it
        }
    }
}
