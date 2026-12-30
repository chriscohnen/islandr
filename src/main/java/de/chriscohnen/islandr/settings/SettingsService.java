package de.chriscohnen.islandr.settings;

import de.chriscohnen.islandr.crypto.EncryptionService;
import de.chriscohnen.islandr.peer.Peer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

@ApplicationScoped
public class SettingsService {

    // ADR-0023 — fallback zone when the resolver is enabled without an explicit
    // domain typed in.
    static final String DEFAULT_DNS_RESOLVER_ZONE = "islandr.internal";

    @Inject EncryptionService encSvc;

    /**
     * The current settings row. Read-only for callers — never mutate the
     * returned entity directly; use {@link #update}.
     */
    public Settings get() {
        Settings s = Settings.findById(Settings.SINGLETON_ID);
        if (s == null) {
            // Should never happen — V3 migration seeds the row.
            throw new WebApplicationException(
                    "settings row missing — DB seed failed; check Flyway logs", 500);
        }
        return s;
    }

    @Transactional
    public Settings update(SettingsDto.UpdateRequest req, String actor) {
        Settings s = get();
        String oldMode = s.privateKeyRetention;
        String newMode = req.privateKeyRetention();
        // BR-038: without a loaded key, "encrypted" would only move the failure
        // to the next device someone creates. Refused on every save, not only
        // on the switch, so an instance already in that state is told too.
        if ("encrypted".equals(newMode) && !encSvc.isConfigured()) {
            throw badRequest("Encrypted key retention needs an encryption key, and none is loaded — "
                    + "set ISLANDR_ENCRYPTION_KEY_PATH or ISLANDR_ENCRYPTION_KEY, or pick another retention mode");
        }

        s.wgSubnet = req.wgSubnet();
        s.wgSubnet6 = (req.wgSubnet6() == null || req.wgSubnet6().isBlank()) ? null : req.wgSubnet6().strip();
        s.wgServerPublicKey = req.wgServerPublicKey();
        s.wgServerEndpoint = req.wgServerEndpoint();
        String allowedIpsMode = (req.allowedIpsMode() == null || req.allowedIpsMode().isBlank())
                ? "MANUAL" : req.allowedIpsMode();
        if ("MANUAL".equals(allowedIpsMode) && (req.wgClientAllowedIps() == null || req.wgClientAllowedIps().isBlank())) {
            throw badRequest("wgClientAllowedIps is required when allowedIpsMode is MANUAL");
        }
        s.allowedIpsMode = allowedIpsMode;
        s.tunnelMode = (req.tunnelMode() == null || req.tunnelMode().isBlank()) ? "SPLIT" : req.tunnelMode();
        s.splitSupernet = (req.splitSupernet() == null || req.splitSupernet().isBlank())
                ? null : req.splitSupernet().strip();
        s.wgClientAllowedIps = req.wgClientAllowedIps();
        s.wgClientDns = (req.wgClientDns() == null || req.wgClientDns().isBlank())
                ? null : req.wgClientDns();
        s.privateKeyRetention = newMode;
        s.gravatarEnabled = req.gravatarEnabled();
        s.oidcAutoProvision = req.oidcAutoProvision();
        s.firewallDryRun = req.firewallDryRun();
        s.selfServicePeerCreation = req.selfServicePeerCreation();
        s.peerSelfShareEnabled = req.peerSelfShareEnabled();
        if (req.externalApiEnabled() != null) s.externalApiEnabled = req.externalApiEnabled();
        // Trusted proxies (issue #80). Null leaves it alone so an older client
        // cannot silently clear it; an empty string is the deliberate "nobody
        // may speak for a client", which is also the default.
        if (req.trustedProxies() != null) {
            try {
                s.trustedProxies = de.chriscohnen.islandr.auth.ClientAddress.validate(req.trustedProxies());
            } catch (IllegalArgumentException e) {
                throw new jakarta.ws.rs.BadRequestException(
                        "trustedProxies: " + e.getMessage()
                                + " — enter IP addresses or CIDRs, separated by commas");
            }
        }
        if (req.clientIpHeader() != null) {
            s.clientIpHeader = req.clientIpHeader().isBlank() ? null : req.clientIpHeader().trim();
        }
        s.wgMtu = (req.wgMtu() != null && req.wgMtu() > 0) ? req.wgMtu() : null;
        s.wgIncludeMtuInConf = req.wgIncludeMtuInConf();
        // null (field omitted) keeps the 25 default; 0 is a valid "keepalive off globally".
        s.wgPersistentKeepalive = req.wgPersistentKeepalive() != null ? req.wgPersistentKeepalive() : 25;
        s.nominatimUrl = (req.nominatimUrl() == null || req.nominatimUrl().isBlank())
                ? null : req.nominatimUrl().strip();
        s.hubLat = req.hubLat();
        s.hubLon = req.hubLon();
        s.hubLocationLabel = (req.hubLocationLabel() == null || req.hubLocationLabel().isBlank())
                ? null : req.hubLocationLabel().strip();
        s.ironRdpEnabled = req.ironRdpEnabled();
        s.activityRetentionDays = (req.activityRetentionDays() != null && req.activityRetentionDays() > 0)
                ? req.activityRetentionDays() : 180;
        s.dnsResolverEnabled = req.dnsResolverEnabled();
        s.dnsResolverZone = (req.dnsResolverZone() == null || req.dnsResolverZone().isBlank())
                ? (s.dnsResolverEnabled ? DEFAULT_DNS_RESOLVER_ZONE : null)
                : req.dnsResolverZone().strip();
        s.dnsHubAlias = (req.dnsHubAlias() == null || req.dnsHubAlias().isBlank())
                ? null : req.dnsHubAlias().strip().toLowerCase(Locale.ROOT);
        s.dnsResolverUpstream = (req.dnsResolverUpstream() == null || req.dnsResolverUpstream().isBlank())
                ? null : req.dnsResolverUpstream().strip();
        s.dnsResolveAllResourcesAndPeers = req.dnsResolveAllResourcesAndPeers();
        s.updatedAt = Instant.now();
        s.updatedBy = actor;

        migrateKeys(oldMode, newMode);
        // No explicit persist() needed — Panache flushes managed entities on commit.
        return s;
    }

    /** Switches TLS to ACME mode (ADR-0019/0020) for the given domain. Does not
     *  itself issue anything — the caller ({@code SettingsResource}) triggers
     *  {@code AcmeService.issueCertificate()} right after, outside this
     *  transaction (issuance is slow; this just persists the operator's choice).
     *
     *  <p>{@code challengeType}/{@code dnsProvider}/{@code dnsApiToken} are all
     *  optional and "keep the existing value if omitted or blank" — so
     *  re-enabling with just a new domain doesn't force re-entering a DNS
     *  provider token that's already on file. {@code dnsApiToken} is meaningless
     *  (and ignored) for the "manual" provider, which needs no API access.
     *  {@code dnsChallengeName} is kept when omitted, but blank clears it. */
    @Transactional
    public Settings enableAcme(String domain, String challengeType, String dnsProvider, String dnsApiToken,
                               String dnsChallengeName, String actor) {
        Settings s = get();
        s.tlsMode = "acme";
        s.acmeDomain = domain.strip();
        if (challengeType != null && !challengeType.isBlank()) {
            if (!"http-01".equals(challengeType) && !"dns-01".equals(challengeType)) {
                throw badRequest("challengeType must be 'http-01' or 'dns-01'");
            }
            s.acmeChallengeType = challengeType;
        } else if (s.acmeChallengeType == null) {
            s.acmeChallengeType = "http-01";
        }
        if (dnsProvider != null && !dnsProvider.isBlank()) {
            if (!"cloudflare".equals(dnsProvider) && !"manual".equals(dnsProvider)) {
                throw badRequest("dnsProvider must be 'cloudflare' or 'manual'");
            }
            s.acmeDnsProvider = dnsProvider;
        }
        if (dnsApiToken != null && !dnsApiToken.isBlank()) {
            s.acmeDnsApiToken = encSvc.isConfigured() ? encSvc.encrypt(dnsApiToken) : dnsApiToken;
        }
        if (dnsChallengeName != null) {
            s.acmeDnsChallengeName = dnsChallengeName.isBlank() ? null : dnsName(dnsChallengeName);
        }
        if ("dns-01".equals(s.acmeChallengeType) && "cloudflare".equals(s.acmeDnsProvider) && s.acmeDnsApiToken == null) {
            throw badRequest("dns-01 with the cloudflare provider needs an API token");
        }
        // A pending Origin-Certificate CSR/key (#42) is superseded — ACME manages
        // tlsCertPem/tlsKeyPem itself from here on.
        s.pendingCsrPem = null;
        s.pendingKeyPem = null;
        s.pendingCsrCreatedAt = null;
        s.updatedAt = Instant.now();
        s.updatedBy = actor;
        return s;
    }

    /** Two labels or more of letters, digits, hyphens and underscores, each at most 63
     *  long and not hyphenated at an end; at most 253 in total. The name ends up in a
     *  provider's URL and in its zone, so anything else is refused here. */
    private static final Pattern DNS_NAME = Pattern.compile(
            "(?=.{1,253}$)([a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?\\.)+[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");

    private static String dnsName(String input) {
        String name = input.strip().toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        if (!DNS_NAME.matcher(name).matches()) {
            throw badRequest("dnsChallengeName must be a full DNS name such as vpn.acme.example.net");
        }
        return name;
    }

    private static WebApplicationException badRequest(String message) {
        return new WebApplicationException(message,
                jakarta.ws.rs.core.Response.status(400).entity(message)
                        .type(jakarta.ws.rs.core.MediaType.TEXT_PLAIN).build());
    }

    @Transactional
    public Settings updateGoogleWorkspace(SettingsDto.GoogleWorkspaceRequest req, String actor) {
        Settings s = get();
        if (req.serviceAccountJson() == null || req.serviceAccountJson().isBlank()) {
            s.googleWsServiceAccountJson = null;
        } else {
            String json = req.serviceAccountJson().strip();
            s.googleWsServiceAccountJson = encSvc.isConfigured() ? encSvc.encrypt(json) : json;
        }
        s.googleWsImpersonationEmail = (req.impersonationEmail() == null || req.impersonationEmail().isBlank())
                ? null : req.impersonationEmail().strip();
        s.updatedAt = Instant.now();
        s.updatedBy = actor;
        return s;
    }

    /**
     * Re-encrypt, decrypt, or null all stored private keys when the retention mode changes.
     * Runs inside the same transaction as {@link #update} so the settings row and key
     * migration are committed atomically.
     */
    private void migrateKeys(String from, String to) {
        if (from == null || from.equals(to)) return;

        List<Peer> peers = Peer.find("privateKeyPem IS NOT NULL").list();
        if (peers.isEmpty()) return;

        if ("plaintext".equals(from) && "encrypted".equals(to)) {
            // The key is known to be loaded here: update() refuses "encrypted" otherwise (BR-038).
            peers.forEach(p -> p.privateKeyPem = encSvc.encrypt(p.privateKeyPem));

        } else if ("encrypted".equals(from) && "plaintext".equals(to)) {
            if (!encSvc.isConfigured()) {
                throw new WebApplicationException(
                        "Cannot decrypt stored keys — no encryption key configured", 400);
            }
            peers.forEach(p -> p.privateKeyPem = encSvc.decrypt(p.privateKeyPem));

        } else if ("never".equals(to)) {
            // Any mode → never: discard all stored keys.
            peers.forEach(p -> p.privateKeyPem = null);
        }
    }
}
