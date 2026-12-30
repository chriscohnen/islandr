package de.chriscohnen.islandr.dns;

import de.chriscohnen.islandr.auth.Auth;
import de.chriscohnen.islandr.settings.SettingsService;
import jakarta.inject.Inject;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Backs the System → DNS status page — a standalone showcase for the
 * built-in resolver (ADR-0023), separate from the toggle itself (which stays
 * in Settings → Netzwerk, same pattern as Firewall's dry-run toggle living in
 * Settings while {@code /firewall} shows its live status).
 */
@Path("/api/v1/dns")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class DnsResource {

    @Inject SettingsService settingsSvc;
    @Inject DnsQueryHandler queryHandler;
    @Inject DnsResolverService resolverSvc;

    @ConfigProperty(name = "islandr.dns.port", defaultValue = "53")
    int port;

    public record StatusResponse(
            boolean enabled,
            // True only while the UDP listener is actually bound — can be
            // false while enabled=true (e.g. missing CAP_NET_BIND_SERVICE on
            // port 53).
            boolean running,
            // dns-tcp-spin: TCP has its own bind step, independent of UDP's —
            // can be false while running=true, e.g. another process (Pi-hole,
            // systemd-resolved) already holding TCP port 53. The resolver
            // still works for every ordinary query (UDP-only is the normal
            // path; RFC 1035's TCP fallback only matters for answers too
            // large for one UDP datagram, never the case for this resolver's
            // own single-address answers) — this is visibility, not a defect.
            boolean tcpRunning,
            String zone,
            java.util.List<String> upstreams,
            // The hub's tunnel address devices ask, IPv4 where it has one. Null when
            // no subnet can be parsed (validated on save, but a page must not fail over it).
            String bindAddress,
            int port,
            long resolvableCount,
            // The exact FQDNs, not just the count — an admin shouldn't have to
            // derive the site slug by hand to know what to test. Paired with
            // which of hub/peer/resource each one belongs to
            // (dns-resolvable-names-typed) — the three sources look identical
            // as bare strings otherwise.
            java.util.List<DnsQueryHandler.ResolvableName> resolvableNames,
            // So the lookup-preview result panel can explain a peer-name
            // answer correctly (bug report 2026-10-03) without a second
            // round-trip to /api/v1/settings just for this one flag.
            boolean dnsResolveAllResourcesAndPeers,
            // "SPLIT" | "FULL" — the split-tunnel hint on the DNS page only
            // concerns split-tunnel peers, so the page needs to know.
            String tunnelMode,
            // Every address the resolver should answer on, IPv4 first, and whether it does.
            java.util.List<ListenAddress> listeners
    ) {}

    /** {@code listening} is false when the address could not be bound: the interface lacks it, or
     *  the port is taken. Devices that were given this address then get no answer. */
    public record ListenAddress(String address, boolean listening) {}

    @GET
    @Path("/status")
    public StatusResponse status(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        var s = settingsSvc.get();
        var cfg = queryHandler.currentConfig();
        java.util.List<ListenAddress> listeners = cfg.listenAddresses().stream()
                .map(a -> new ListenAddress(a, resolverSvc.isListeningOn(a))).toList();
        java.util.List<DnsQueryHandler.ResolvableName> names = queryHandler.resolvableNames();
        return new StatusResponse(
                s.dnsResolverEnabled, resolverSvc.isRunning(), resolverSvc.isTcpRunning(), cfg.zone(), cfg.upstreams(),
                listeners.isEmpty() ? null : listeners.get(0).address(), port, names.size(), names,
                s.dnsResolveAllResourcesAndPeers, s.tunnelMode, listeners);
    }

    /** {@code sourceIp}, when set, switches the lookup from the forgiving
     *  admin preview to the *exact* real resolver path ({@link
     *  DnsQueryHandler#resolve}) as seen from that peer's tunnel IP — the
     *  only way to actually answer "would this specific peer's real DNS
     *  query work" without needing a live WireGuard round-trip to test it.
     *  Requires the full FQDN (no zone-append/bare-name shortcuts — a real
     *  query never gets those either). */
    public record LookupRequest(@NotBlank String name, String sourceIp,
                                @jakarta.validation.constraints.Pattern(regexp = "^(auto|A|AAAA|PTR)?$") String type) {
        public LookupRequest(String name, String sourceIp) { this(name, sourceIp, null); }
    }

    /** {@code result}: "answer" | "nxdomain" | "not-managed". {@code fqdn} is
     *  the canonical name that actually matched — worth showing since the
     *  zone-append/bare-name shortcuts mean it can differ from what was typed.
     *  {@code upstream} is which configured upstream server actually answered
     *  a "not-managed" lookup — null for "answer"/"nxdomain" (those never
     *  leave the zone) and also null if every upstream timed out.
     *  {@code grantedUsers} is only populated for a {@code nameKind="resource"}
     *  answer *and* only when {@code sourceIp} was omitted: the plain preview
     *  skips the ACL check (see {@link DnsQueryHandler#resolveForAdminPreview}),
     *  so it resolving a name here says nothing about which real peer, if any,
     *  would actually get an answer on the wire — this lists them so the admin
     *  doesn't have to separately cross-check the ACL matrix. Meaningless
     *  (and omitted) once {@code sourceIp} already pins it down to one peer.
     *  {@code nameKind}: "hub" | "peer" | "resource" | null (for a non-"answer"
     *  result) — a hub or peer name isn't governed by resource grants at all
     *  (bug report 2026-10-03: a peer name was showing the resource-grants
     *  "no one can reach this" message), so the frontend needs to know which
     *  kind of name it's explaining before it picks a message. */
    public record LookupResponse(String result, String ip, String fqdn, String upstream,
                                  java.util.List<String> grantedUsers, String nameKind,
                                  String ip6, java.util.List<String> names) {
        public LookupResponse(String result, String ip, String fqdn, String upstream,
                              java.util.List<String> grantedUsers, String nameKind) {
            this(result, ip, fqdn, upstream, grantedUsers, nameKind, null, null);
        }
    }

    @POST
    @Path("/lookup")
    public LookupResponse lookup(@Context ContainerRequestContext ctx, @Valid LookupRequest body) {
        Auth.requireAdmin(ctx);
        boolean asPeer = body.sourceIp() != null && !body.sourceIp().isBlank();
        String typed = body.name().trim();
        String type = body.type() == null || body.type().isBlank() ? "auto" : body.type();
        String arpa = DnsQueryHandler.isReverseName(typed) ? typed : DnsQueryHandler.reverseName(typed);
        if (type.equals("PTR") && arpa == null) {
            throw new jakarta.ws.rs.BadRequestException("PTR needs an IP address or an in-addr.arpa / ip6.arpa name");
        }
        if (arpa != null && (type.equals("auto") || type.equals("PTR"))) {
            // An address (or arpa name): the PTR lookup, same rules as a real query.
            DnsQueryHandler.Resolution rev = asPeer
                    ? queryHandler.resolveReverse(arpa, body.sourceIp().trim())
                    : queryHandler.resolveReverseForAdminPreview(arpa);
            if (rev instanceof DnsQueryHandler.Resolution.Answer a) {
                java.util.List<String> all = a.resourceId() == null ? null : queryHandler.resourceNames(a.resourceId());
                // Grants of the resource behind the address, as for a name lookup; a hub or
                // peer address has none, and a tested peer's own outcome needs no list.
                java.util.List<String> granted = (asPeer || a.resourceId() == null)
                        ? null : queryHandler.grantedUserLabels(a.resourceId());
                return new LookupResponse("answer", a.ip(), a.fqdn(), null, granted, "reverse", null, all);
            }
            if (rev instanceof DnsQueryHandler.Resolution.NxDomain) {
                return new LookupResponse("nxdomain", null, null, null, null, null);
            }
            // Outside the tunnel subnets: the upstream answers PTR queries, this preview does not ask it.
            return new LookupResponse("not-managed", null, null, null, null, null);
        }
        DnsQueryHandler.Resolution r = asPeer
                ? queryHandler.resolve(body.name(), body.sourceIp().trim())
                : queryHandler.resolveForAdminPreview(body.name());
        if (r instanceof DnsQueryHandler.Resolution.Answer a) {
            DnsQueryHandler.ResolvableNameKind kind = queryHandler.kindOfAnswer(a);
            // Grants are a resource concept — a hub answer is unconditional and
            // a peer answer is governed by ownership/self-share, neither has a
            // "list of users with a grant" to show.
            java.util.List<String> granted = (asPeer || kind != DnsQueryHandler.ResolvableNameKind.RESOURCE)
                    ? null : queryHandler.grantedUserLabels(a.resourceId());
            String kindName = kind.name().toLowerCase(java.util.Locale.ROOT);
            // A or AAAA asked for, but the name has no address of that family: NODATA.
            if ((type.equals("A") || type.equals("AAAA"))
                    && DnsResolverService.addressFor(type.equals("A") ? 1 : 28, a.ip(), a.ip6()) == null) {
                return new LookupResponse("nodata", null, a.fqdn(), null, null, kindName);
            }
            java.util.List<String> all = a.resourceId() == null ? null : queryHandler.resourceNames(a.resourceId());
            // A or AAAA asked for: show only the address of that family, as a client would get it.
            if (type.equals("A") || type.equals("AAAA")) {
                String address = DnsResolverService.addressStringFor(type.equals("A") ? 1 : 28, a.ip(), a.ip6());
                return new LookupResponse("answer", address, a.fqdn(), null, granted, kindName, null, all);
            }
            return new LookupResponse("answer", a.ip(), a.fqdn(), null, granted, kindName, a.ip6(), all);
        }
        if (r instanceof DnsQueryHandler.Resolution.NxDomain) {
            return new LookupResponse("nxdomain", null, null, null, null, null);
        }
        // Outside the managed zone — actually ask the configured upstream(s)
        // instead of just reporting "would be forwarded" (a live, on-demand,
        // admin-triggered query; never part of the resolver's own hot path).
        DnsResolverService.UpstreamAnswer up = resolverSvc.queryUpstreamForPreview(body.name());
        if (up != null) {
            return new LookupResponse("not-managed", up.ip(), null, up.upstream(), null, null);
        }
        return new LookupResponse("not-managed", null, null, null, null, null);
    }
}
