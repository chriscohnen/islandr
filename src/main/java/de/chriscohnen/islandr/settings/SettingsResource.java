package de.chriscohnen.islandr.settings;

import de.chriscohnen.islandr.acme.AcmeException;
import de.chriscohnen.islandr.acme.AcmeService;
import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.auth.Auth;
import de.chriscohnen.islandr.auth.AuthContext;
import de.chriscohnen.islandr.crypto.EncryptionService;
import de.chriscohnen.islandr.dns.DnsResolverService;
import de.chriscohnen.islandr.tls.HubCertificateService;
import de.chriscohnen.islandr.tls.TlsService;
import de.chriscohnen.islandr.wg.WgAdapter;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.validation.Valid;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Path("/api/v1/settings")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class SettingsResource {

    @Inject SettingsService settings;
    @Inject AuditService audit;
    @Inject de.chriscohnen.islandr.audit.AuditRetentionJob auditRetention;
    @Inject WgAdapter wg;
    @Inject EncryptionService encSvc;
    @Inject TlsService tlsSvc;
    @Inject HubCertificateService hubCertSvc;
    @Inject AcmeService acmeSvc;
    @Inject DnsResolverService dnsResolverSvc;
    @Inject de.chriscohnen.islandr.firewall.WanInterface wanIface;
    @Inject de.chriscohnen.islandr.firewall.WritePause firewallPause;
    @Inject de.chriscohnen.islandr.firewall.RulesetService rulesets;

    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "islandr.wg.interface")
    String wgInterface;

    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "quarkus.application.version", defaultValue = "dev")
    String appVersion;

    /** What the environment names as trusted proxies — reported so the console
     *  can warn that clearing the field will not survive a restart while this
     *  is still set (see {@link TrustedProxyBootstrap}). */
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "islandr.auth.trusted-proxies")
    java.util.Optional<String> trustedProxiesSeed;

    @GET
    public SettingsDto.Response get(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        return toResponse(settings.get());
    }

    @PUT
    public SettingsDto.Response update(@Context ContainerRequestContext ctx,
                                       @Valid SettingsDto.UpdateRequest body) {
        AuthContext actor = Auth.requireAdmin(ctx);
        Map<String, Object> before = settingsSnapshot(settings.get());
        Settings after = settings.update(body, actor.principal());
        audit.logUpdate(actor.principal(), "settings.update", "Settings:singleton",
                before, settingsSnapshot(after));
        // Starts/stops the DNS resolver listener (ADR-0023) to match the just-saved
        // dnsResolverEnabled flag — no CDI "settings changed" event bus exists yet,
        // this is the simplest hook that keeps the two in sync without polling.
        dnsResolverSvc.reconcile();
        return toResponse(after);
    }

    /**
     * The edge-hub feature switch (settings-edge-hubs-toggle). Its own
     * endpoint rather than a field on the big settings PUT, so turning a
     * feature on does not mean re-sending the WireGuard configuration.
     *
     * <p>Refuses to switch off while edge hubs exist. Hiding a concept that is
     * still doing work does not simplify an install, it makes it harder to
     * reason about: peers would keep dialling an edge the console no longer
     * mentions.
     */
    @PUT
    @Path("/edge-hubs")
    @Transactional
    public SettingsDto.Response setEdgeHubsEnabled(@Context ContainerRequestContext ctx,
                                                   @Valid SettingsDto.EdgeHubsToggleRequest body) {
        AuthContext actor = Auth.requireAdmin(ctx);
        Settings s = settings.get();
        if (!body.edgeHubsEnabled() && de.chriscohnen.islandr.acl.EdgeHub.count() > 0) {
            throw new jakarta.ws.rs.WebApplicationException(
                    jakarta.ws.rs.core.Response.status(jakarta.ws.rs.core.Response.Status.CONFLICT)
                            .entity("edge hubs are still configured — delete them first, otherwise "
                                    + "their peers would keep dialling a hub this console no longer "
                                    + "shows.")
                            .build());
        }
        boolean before = s.edgeHubsEnabled;
        s.edgeHubsEnabled = body.edgeHubsEnabled();
        if (before != s.edgeHubsEnabled) {
            audit.logUpdate(actor.principal(), "settings.update", "Settings:singleton",
                    java.util.Map.of("edgeHubsEnabled", before),
                    java.util.Map.of("edgeHubsEnabled", s.edgeHubsEnabled));
        }
        return toResponse(s);
    }

    /**
     * egress-via-hub: which interface traffic to external sites leaves by.
     * Its own endpoint for the same reason as {@code /edge-hubs}. Null or
     * blank goes back to detection. The ruleset is rebuilt right away — the
     * masquerade rule names the interface.
     */
    @PUT
    @Path("/wan-interface")
    public SettingsDto.Response setWanInterface(@Context ContainerRequestContext ctx,
                                                @Valid SettingsDto.WanInterfaceRequest body) {
        AuthContext actor = Auth.requireAdmin(ctx);
        String value = body.wanInterface() == null || body.wanInterface().isBlank()
                ? null : body.wanInterface().trim();
        String before = io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().call(() -> {
            Settings s = settings.get();
            String old = s.wanInterface;
            s.wanInterface = value;
            return old;
        });
        if (!java.util.Objects.equals(before, value)) {
            audit.logUpdate(actor.principal(), "settings.update", "Settings:singleton",
                    java.util.Collections.singletonMap("wanInterface", before),
                    java.util.Collections.singletonMap("wanInterface", value));
            rulesets.recomputeFromHook();
        }
        return io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().call(() -> toResponse(settings.get()));
    }

    /** resource-links-by-name: portal links by DNS name instead of IP. Own
     *  endpoint like {@code /edge-hubs}. */
    @PUT
    @Path("/portal-links")
    public SettingsDto.Response setPortalLinks(@Context ContainerRequestContext ctx,
                                               SettingsDto.PortalLinksRequest body) {
        AuthContext actor = Auth.requireAdmin(ctx);
        boolean before = io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().call(() -> {
            Settings s = settings.get();
            boolean old = s.portalLinksUseDnsName;
            s.portalLinksUseDnsName = body.portalLinksUseDnsName();
            return old;
        });
        if (before != body.portalLinksUseDnsName()) {
            audit.logUpdate(actor.principal(), "settings.update", "Settings:singleton",
                    java.util.Map.of("portalLinksUseDnsName", before),
                    java.util.Map.of("portalLinksUseDnsName", body.portalLinksUseDnsName()));
        }
        return io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().call(() -> toResponse(settings.get()));
    }

    /** psk-default-on: whether new devices get a pre-shared key by default. Own endpoint like {@code /portal-links}. */
    @PUT
    @Path("/psk-default")
    public SettingsDto.Response setPskDefault(@Context ContainerRequestContext ctx,
                                              SettingsDto.PskDefaultRequest body) {
        AuthContext actor = Auth.requireAdmin(ctx);
        boolean before = io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().call(() -> {
            Settings s = settings.get();
            boolean old = s.pskByDefault;
            s.pskByDefault = body.pskByDefault();
            return old;
        });
        if (before != body.pskByDefault()) {
            audit.logUpdate(actor.principal(), "settings.update", "Settings:singleton",
                    java.util.Map.of("pskByDefault", before),
                    java.util.Map.of("pskByDefault", body.pskByDefault()));
        }
        return io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().call(() -> toResponse(settings.get()));
    }

    /** Smallest retention an admin can pick: a shorter log is no evidence of anything. */
    static final int MIN_AUDIT_RETENTION_DAYS = 30;

    /**
     * audit-retention: how long audit entries are kept; 0 keeps them forever.
     * The only way entries leave the log (there is no delete endpoint). The
     * change itself is audited.
     */
    @PUT
    @Path("/audit-retention")
    public SettingsDto.Response setAuditRetention(@Context ContainerRequestContext ctx,
                                                  @Valid SettingsDto.AuditRetentionRequest body) {
        AuthContext actor = Auth.requireAdmin(ctx);
        int days = body == null || body.days() == null ? 0 : body.days();
        if (days != 0 && days < MIN_AUDIT_RETENTION_DAYS) {
            throw new jakarta.ws.rs.BadRequestException(
                    "retention must be 0 (keep forever) or at least " + MIN_AUDIT_RETENTION_DAYS + " days");
        }
        // Entries past the new window go at once, not at the next daily run, so the
        // admin sees the effect. That cannot be undone, so it needs a yes first.
        long affected = auditRetention.countPast(days, java.time.Instant.now());
        if (affected > 0 && !Boolean.TRUE.equals(body == null ? null : body.confirm())) {
            throw new jakarta.ws.rs.WebApplicationException(
                    jakarta.ws.rs.core.Response.status(409)
                            .type(jakarta.ws.rs.core.MediaType.APPLICATION_JSON)
                            .entity(java.util.Map.of("wouldDelete", affected))
                            .build());
        }
        int before = io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().call(() -> {
            Settings s = settings.get();
            int old = s.auditRetentionDays;
            s.auditRetentionDays = days;
            return old;
        });
        if (before != days) {
            audit.logUpdate(actor.principal(), "settings.update", "Settings:singleton",
                    java.util.Map.of("auditRetentionDays", before),
                    java.util.Map.of("auditRetentionDays", days));
        }
        if (days > 0) auditRetention.prune(java.time.Instant.now());
        return io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().call(() -> toResponse(settings.get()));
    }

    @PUT
    @Path("/tls")
    public SettingsDto.Response updateTls(@Context ContainerRequestContext ctx,
                                          @Valid SettingsDto.TlsRequest body) {
        AuthContext actor = Auth.requireAdmin(ctx);
        TlsService.PemBundle bundle = TlsService.splitPemBundle(body.pem());
        String keyPem = tlsSvc.resolveKeyPem(bundle);
        Settings after = tlsSvc.updateManagedCertificate(bundle.certPem(), keyPem, actor.principal());
        audit.logUpdate(actor.principal(), "settings.tls_update", "Settings:singleton",
                null, Map.of("tlsMode", after.tlsMode));
        return toResponse(after);
    }

    /** Generates a private key + CSR for the Origin Server Certificate tab (#42) so an
     *  admin can bring it to an external CA themselves, instead of pasting an
     *  already-issued key/cert pair. The CSR stays visible/pending until a matching
     *  certificate is uploaded (PUT above, cert-only paste), ACME is enabled instead,
     *  or the admin uploads their own key+cert pair — all three clear it. */
    @POST
    @Path("/tls/csr")
    public SettingsDto.Response generateTlsCsr(@Context ContainerRequestContext ctx,
                                               @Valid SettingsDto.CsrRequest body) {
        AuthContext actor = Auth.requireAdmin(ctx);
        Settings after = tlsSvc.generateCsr(body.domain(), actor.principal());
        audit.logUpdate(actor.principal(), "settings.tls_csr_generate", "Settings:singleton",
                null, Map.of("domain", body.domain()));
        return toResponse(after);
    }

    @DELETE
    @Path("/tls")
    public SettingsDto.Response resetTls(@Context ContainerRequestContext ctx) {
        AuthContext actor = Auth.requireAdmin(ctx);
        Settings after = tlsSvc.resetToDummy(actor.principal());
        audit.logUpdate(actor.principal(), "settings.tls_reset", "Settings:singleton",
                null, Map.of("tlsMode", after.tlsMode));
        return toResponse(after);
    }

    /** Switches to ACME mode and runs one issuance attempt synchronously (up to
     *  {@code islandr.acme.poll-timeout}, ~60s default) — the same "block on a
     *  slow admin action, surface the result" pattern as "Read from WireGuard".
     *  A failure is recorded on Settings (acmeLastError) by {@link AcmeService}
     *  itself and returned as a normal 200 with that field populated, not a 5xx —
     *  enabling ACME with a bad domain is a validation-style outcome, not a
     *  server error, and the mode/domain the admin chose stays saved either way
     *  so the scheduler retries automatically. */
    @PUT
    @Path("/acme")
    public SettingsDto.Response enableAcme(@Context ContainerRequestContext ctx,
                                           @Valid SettingsDto.AcmeRequest body) {
        AuthContext actor = Auth.requireAdmin(ctx);
        settings.enableAcme(body.domain(), body.challengeType(), body.dnsProvider(), body.dnsApiToken(),
                body.dnsChallengeName(), actor.principal());
        try {
            acmeSvc.issueCertificate();
        } catch (AcmeException e) {
            // already recorded on Settings.acmeLastError — surfaced via toResponse below
        }
        Settings after = settings.get();
        audit.logUpdate(actor.principal(), "settings.acme_enable", "Settings:singleton",
                null, Map.of("tlsMode", after.tlsMode, "acmeDomain", after.acmeDomain,
                        "acmeLastError", after.acmeLastError == null ? "" : after.acmeLastError));
        return toResponse(after);
    }

    /** Resumes a "manual" dns-01 challenge (ADR-0020) once the admin has added
     *  the TXT record {@code enableAcme} above asked for. Same "block and
     *  surface acmeLastError on failure, not a 5xx" pattern as enableAcme. */
    @POST
    @Path("/acme/dns-continue")
    @Consumes(MediaType.WILDCARD)  // no body — don't reject for missing Content-Type
    public SettingsDto.Response continueAcmeDns(@Context ContainerRequestContext ctx) {
        AuthContext actor = Auth.requireAdmin(ctx);
        try {
            acmeSvc.continueManualDnsChallenge();
        } catch (AcmeException e) {
            // already recorded on Settings.acmeLastError — surfaced via toResponse below
        }
        Settings after = settings.get();
        audit.logUpdate(actor.principal(), "settings.acme_dns_continue", "Settings:singleton",
                null, Map.of("tlsMode", after.tlsMode,
                        "acmeLastError", after.acmeLastError == null ? "" : after.acmeLastError));
        return toResponse(after);
    }

    /** Aborts an in-progress ACME onboarding attempt — always clears a stuck
     *  manual dns-01 pending challenge; only resets the TLS mode back to
     *  "none" if no certificate has actually been issued yet (see
     *  {@link AcmeService#cancel}), so cancelling never discards an
     *  already-working certificate. */
    @DELETE
    @Path("/acme")
    public SettingsDto.Response cancelAcme(@Context ContainerRequestContext ctx) {
        AuthContext actor = Auth.requireAdmin(ctx);
        acmeSvc.cancel(actor.principal());
        Settings after = settings.get();
        audit.logUpdate(actor.principal(), "settings.acme_cancel", "Settings:singleton",
                null, Map.of("tlsMode", after.tlsMode));
        return toResponse(after);
    }

    /**
     * Generates a self-signed certificate for the hub's own names — for the
     * installation that has no domain and therefore nothing a public CA could
     * ever issue against.
     *
     * <p>Refused when a managed or ACME certificate is in place: replacing a
     * trusted certificate with an untrusted one is a downgrade, and never what
     * a click on this was meant to do.
     */
    @POST
    @Path("/tls/self-signed")
    @Consumes(MediaType.WILDCARD)
    public SettingsDto.Response generateSelfSigned(@Context ContainerRequestContext ctx) throws Exception {
        AuthContext actor = Auth.requireAdmin(ctx);
        String fingerprint = hubCertSvc.regenerate();
        Settings after = settings.get();
        audit.logUpdate(actor.principal(), "settings.tls_self_signed", "Settings:singleton",
                null, Map.of("tlsMode", after.tlsMode, "sha256", fingerprint));
        return toResponse(after);
    }

    private SettingsDto.Response toResponse(Settings s) {
        // "acme" and "selfsigned" store their certificate in the same
        // tlsCertPem/tlsKeyPem columns as "managed" — same expiry/cert-info
        // display applies to all three.
        boolean hasCert = "managed".equals(s.tlsMode) || "acme".equals(s.tlsMode)
                || HubCertificateService.MODE.equals(s.tlsMode);
        Instant expiresAt = hasCert ? tlsSvc.certificateExpiresAt(s.tlsCertPem) : null;
        TlsService.CertInfo certInfo = hasCert ? tlsSvc.certificateInfo(s.tlsCertPem) : null;
        return SettingsDto.Response.from(s, appVersion, encSvc.isConfigured(), wgInterface, expiresAt, certInfo,
                trustedProxiesSeed.filter(v -> !v.isBlank()).orElse(null),
                hubCertSvc.currentFingerprint(s),
                hubCertSvc.namesOutOfDate(s),
                String.join(", ", hubCertSvc.hubNames(s)),
                wanIface.detected(),
                firewallPause.supported());
    }

    /** Recomputes the client {@code AllowedIPs} preview from unsaved form values,
     *  so the Settings UI can show the actual result live while an admin edits
     *  tunnel mode / Auto-Manual / supernet, instead of only after a save.
     *  Any parameter left null/blank falls back to the currently saved setting. */
    @GET
    @Path("/allowed-ips-preview")
    public SettingsDto.AllowedIpsPreview allowedIpsPreview(
            @Context ContainerRequestContext ctx,
            @QueryParam("tunnelMode") String tunnelMode,
            @QueryParam("allowedIpsMode") String allowedIpsMode,
            @QueryParam("wgClientAllowedIps") String wgClientAllowedIps,
            @QueryParam("splitSupernet") String splitSupernet) {
        Auth.requireAdmin(ctx);
        Settings s = settings.get();
        String effectiveTunnelMode = (tunnelMode == null || tunnelMode.isBlank()) ? s.tunnelMode : tunnelMode;
        String effectiveAllowedIpsMode = (allowedIpsMode == null || allowedIpsMode.isBlank()) ? s.allowedIpsMode : allowedIpsMode;
        String effectiveManualValue = (wgClientAllowedIps == null) ? s.wgClientAllowedIps : wgClientAllowedIps;

        // Without an IPv4 subnet no IPv4 network is routed (BR-050), so none is counted or suggested for either.
        java.util.List<String> siteCidrs = de.chriscohnen.islandr.acl.Site.clientRoutedCidrs().stream()
                .filter(c -> s.hubIp4() != null || c.contains(":")).toList();
        String preview = de.chriscohnen.islandr.peer.AllowedIpsCalculator.compute(
                effectiveTunnelMode, effectiveAllowedIpsMode, effectiveManualValue,
                s.wgSubnet, s.wgSubnet6, splitSupernet, siteCidrs,
                s.effectiveClientDns(), true);

        int outsideCount = 0;
        if ("SPLIT".equals(effectiveTunnelMode) && "AUTO".equals(effectiveAllowedIpsMode)
                && splitSupernet != null && !splitSupernet.isBlank()) {
            de.chriscohnen.islandr.peer.IpSubnet supernet;
            try {
                supernet = de.chriscohnen.islandr.peer.IpSubnet.parse(splitSupernet.trim());
            } catch (IllegalArgumentException e) {
                supernet = null; // malformed — fail safe by counting every site as uncovered
            }
            for (String cidr : siteCidrs) {
                boolean covered = false;
                if (supernet != null) {
                    try {
                        covered = supernet.containsSubnet(de.chriscohnen.islandr.peer.IpSubnet.parse(cidr));
                    } catch (IllegalArgumentException ignored) {
                        // malformed site CIDR — not coverable, counts as outside
                    }
                }
                if (!covered) outsideCount++;
            }
        }

        SubnetSuggester.Supernets suggested = SubnetSuggester.supernets(siteCidrs);
        return new SettingsDto.AllowedIpsPreview(preview, outsideCount, suggested.wide(), suggested.narrow());
    }

    /** A random VPN subnet of the requested size (prefix 16–24), clear of the networks
     *  the hub already routes to. A new {@code seed} gives a different one. */
    @GET
    @Path("/subnet-suggestion")
    public SettingsDto.SubnetSuggestion subnetSuggestion(
            @Context ContainerRequestContext ctx,
            @QueryParam("prefix") @jakarta.ws.rs.DefaultValue("24") int prefix,
            @QueryParam("seed") @jakarta.ws.rs.DefaultValue("0") long seed) {
        Auth.requireAdmin(ctx);
        String cidr = SubnetSuggester.randomSubnet(prefix, de.chriscohnen.islandr.acl.Site.clientRoutedCidrs(), seed)
                .orElseThrow(() -> new jakarta.ws.rs.BadRequestException("no subnet of that size fits"));
        return new SettingsDto.SubnetSuggestion(cidr, SubnetSuggester.hubAddress(cidr), SubnetSuggester.capacity(prefix));
    }

    @GET
    @Path("/wg-probe")
    public Response wgProbe(@Context ContainerRequestContext ctx,
                            @QueryParam("iface") String iface) {
        Auth.requireAdmin(ctx);
        String effectiveIface = (iface != null && !iface.isBlank()) ? iface : wgInterface;
        WgAdapter.ServerInfo info = wg.probeServer(effectiveIface);
        if (info == null) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(Map.of("error", "wg interface not accessible",
                                   "iface", effectiveIface))
                    .build();
        }
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("iface", effectiveIface);
        result.put("publicKey", info.publicKey());
        result.put("listenPort", info.listenPort());
        result.put("peerCount", info.peerCount());
        result.put("ifStatus", info.ifStatus());
        result.put("mtu", info.mtu() > 0 ? info.mtu() : null);
        result.put("ipv4Cidr", info.ipv4Cidr());
        result.put("ipv6Cidr", info.ipv6Cidr());
        // Auto-save probed MTU so it survives page reloads without manual adoption.
        if (info.mtu() > 0) {
            saveProbedMtu(info.mtu());
        }
        return Response.ok(result).build();
    }

    @jakarta.transaction.Transactional
    void saveProbedMtu(int mtu) {
        Settings s = settings.get();
        if (s.wgMtu == null || s.wgMtu != mtu) {
            s.wgMtu = mtu;
        }
    }

    @POST
    @Path("/wg-set-mtu")
    public Response setIfMtu(@Context ContainerRequestContext ctx,
                             @QueryParam("iface") String iface) {
        AuthContext a = Auth.requireAdmin(ctx);
        Settings s = settings.get();
        if (s.wgMtu == null || s.wgMtu <= 0) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "no MTU configured in settings")).build();
        }
        String effectiveIface = (iface != null && !iface.isBlank()) ? iface : wgInterface;
        try {
            wg.setIfMtu(effectiveIface, s.wgMtu);
            audit.logEvent(a.principal(), "settings.set_mtu", "Firewall:ruleset",
                    Map.of("iface", effectiveIface, "mtu", s.wgMtu));
            return Response.noContent().build();
        } catch (Exception e) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(Map.of("error", e.getMessage())).build();
        }
    }

    @PUT
    @Path("/google-workspace")
    public SettingsDto.Response updateGoogleWorkspace(@Context ContainerRequestContext ctx,
                                                      SettingsDto.GoogleWorkspaceRequest body) {
        AuthContext actor = Auth.requireAdmin(ctx);
        Settings after = settings.updateGoogleWorkspace(body == null
                ? new SettingsDto.GoogleWorkspaceRequest(null, null) : body, actor.principal());
        return googleWorkspaceChanged(actor, after);
    }

    @DELETE
    @Path("/google-workspace")
    @Consumes(MediaType.WILDCARD)
    public SettingsDto.Response removeGoogleWorkspace(@Context ContainerRequestContext ctx) {
        AuthContext actor = Auth.requireAdmin(ctx);
        return googleWorkspaceChanged(actor, settings.removeGoogleWorkspace(actor.principal()));
    }

    private SettingsDto.Response googleWorkspaceChanged(AuthContext actor, Settings after) {
        audit.logUpdate(actor.principal(), "settings.google_ws_update", "Settings:singleton",
                null, java.util.Map.of("googleWsConfigured", after.googleWsServiceAccountJson != null));
        return toResponse(after);
    }

    private static Map<String, Object> settingsSnapshot(Settings s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("wgSubnet", s.wgSubnet);
        m.put("wgSubnet6", s.wgSubnet6);
        m.put("wgServerPublicKey", s.wgServerPublicKey);
        m.put("wgServerEndpoint", s.wgServerEndpoint);
        m.put("wgClientAllowedIps", s.wgClientAllowedIps);
        m.put("wgClientDns", s.wgClientDns == null ? "" : s.wgClientDns);
        m.put("privateKeyRetention", s.privateKeyRetention);
        m.put("gravatarEnabled", s.gravatarEnabled);
        return m;
    }
}
