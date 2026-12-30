package de.chriscohnen.islandr.dashboard;

import de.chriscohnen.islandr.acl.Resource;
import de.chriscohnen.islandr.acl.ResourcePort;
import de.chriscohnen.islandr.acl.Role;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.auth.Auth;
import de.chriscohnen.islandr.firewall.FirewallState;
import de.chriscohnen.islandr.hosthealth.HostHealthSampler;
import de.chriscohnen.islandr.identity.OidcProvider;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.user.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Read-only KPI roll-up for the admin dashboard. One round-trip instead of
 * six against individual list endpoints. All counts are point-in-time —
 * the UI re-fetches on the manual "Aktualisieren" button.
 */
@Path("/api/v1/dashboard")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class DashboardResource {

    /** How many recent audit + peer rows the strip shows. Small by design. */
    static final int STRIP_SIZE = 8;

    /**
     * Cap for resources on the topology outer ring. Above this the labels
     * collide. Frontend renders the rest as "+N weitere".
     */
    static final int TOPOLOGY_RESOURCE_CAP = 24;

    /** Live-peer window: a peer counts as "live" if it handshook this recently. */
    static final Duration TOPOLOGY_LIVE_WINDOW = Duration.ofMinutes(5);

    /**
     * topology-peer-detail-levels: raised from the old flat 12 to the point
     * where tier 3's collapsed summary takes over anyway — beyond this,
     * tier 1/2 never show individual peers, so shipping their full detail
     * would be wasted payload. "ab etwa vierzig Peers" per the task brief,
     * matching where an orbit of individual dots starts getting unreadable.
     */
    static final int TOPOLOGY_LIVE_PEER_CAP = 40;

    @PersistenceContext EntityManager em;
    @jakarta.inject.Inject HostHealthSampler hostHealth;
    @jakarta.inject.Inject OperationsCheck operations;
    @jakarta.inject.Inject de.chriscohnen.islandr.firewall.WritePause pause;
    @jakarta.inject.Inject de.chriscohnen.islandr.wg.WgAdapter wg;
    @jakarta.inject.Inject de.chriscohnen.islandr.dns.DnsQueryHandler dns;
    @jakarta.inject.Inject de.chriscohnen.islandr.dns.DnsResolverService dnsResolver;
    @jakarta.inject.Inject de.chriscohnen.islandr.dns.DnsQueryStats dnsStats;
    @jakarta.inject.Inject de.chriscohnen.islandr.peer.TrafficWindowStats trafficWindow;

    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "islandr.wg.interface")
    String wgInterface;

    /**
     * Peers on the interface whose public key is not in the database. Islandr
     * never writes {@code /etc/wireguard/<iface>.conf}, so on an adopted hub these
     * are the peers nobody imported: they keep connecting, and because the
     * generated ruleset only filters forwarded traffic they still reach the hub
     * itself. Surfacing the count turns a blind spot into a decision.
     *
     * @return the count, or -1 when the interface could not be read — a dashboard
     *         must not fail because {@code wg} is unreachable
     */
    private long countUnmanagedPeers() {
        try {
            Set<String> known = Peer.<Peer>listAll().stream()
                    .map(p -> p.publicKey).collect(java.util.stream.Collectors.toSet());
            return wg.showPeers(wgInterface).stream()
                    .filter(ps -> !known.contains(ps.publicKey()))
                    .count();
        } catch (RuntimeException e) {
            return -1;
        }
    }

    @GET
    public DashboardDto.Response get(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);

        long peerTotal = Peer.count();
        long peerEnabled = Peer.count("enabled", true);
        long lastSeen24h = Peer.count(
                "lastSeenAt is not null and lastSeenAt >= ?1",
                Instant.now().minus(Duration.ofHours(24)));
        long unmanagedPeers = countUnmanagedPeers();

        long userTotal = User.count();
        long userAdmins = User.count("isAdmin", true);

        long roleTotal = Role.count();
        long rolesWithGrants = ((Number) em.createQuery(
                        "select count(distinct g.roleId) from RoleResourceGrant g")
                .getSingleResult()).longValue();

        long siteTotal = Site.count();
        long resTotal = Resource.count();
        long portTotal = ResourcePort.count();

        Settings s = Settings.findById(Settings.SINGLETON_ID);
        OidcProvider activeOidc = OidcProvider.find("enabled", true).firstResult();
        DashboardDto.SetupStatus setup = new DashboardDto.SetupStatus(
                s != null && !s.wgServerPublicKey.startsWith("PLACEHOLDER"),
                activeOidc == null ? null : activeOidc.providerKey,
                User.count("passwordHash is not null") > 0,
                s == null ? "never" : s.privateKeyRetention,
                s != null && s.gravatarEnabled,
                s != null && pause.active());

        List<DashboardDto.AuditEntry> audit = AuditLog.<AuditLog>find(
                "order by createdAt desc, id desc").page(0, STRIP_SIZE).list().stream()
                .map(a -> new DashboardDto.AuditEntry(a.id, a.actor, a.action, a.target, a.createdAt))
                .toList();

        // Recent peers: prefer lastSeenAt (when activity-poller is live);
        // fall back to createdAt for the bootstrap case where nothing has
        // checked in yet. Both branches deliver something useful for the UI.
        List<Peer> peerRows = Peer.<Peer>find(
                        "order by case when lastSeenAt is null then 0 else 1 end desc, "
                                + "lastSeenAt desc, createdAt desc")
                .page(0, STRIP_SIZE).list();
        // Name resolution: one IN query for the involved users, then a map lookup.
        // Site peers have no owner by design (userId is null), so a null name is
        // the normal case here, not an error — the UI renders a dash for it. The
        // API must not invent a label: this response is language-neutral, and the
        // previous placeholder ("(gelöscht)") was both hardcoded German and wrong,
        // calling every gateway's missing owner a deleted account.
        Map<String, String> userNames = new HashMap<>();
        if (!peerRows.isEmpty()) {
            List<String> userIds = peerRows.stream()
                    .map(p -> p.userId).filter(java.util.Objects::nonNull).distinct().toList();
            if (!userIds.isEmpty()) {
                for (User u : User.<User>list("id in ?1", userIds)) {
                    userNames.put(u.id, u.name);
                }
            }
        }
        List<DashboardDto.PeerEntry> peers = peerRows.stream()
                .map(p -> new DashboardDto.PeerEntry(
                        p.id, p.name, p.userId,
                        p.userId == null ? null : userNames.get(p.userId),
                        p.assignedIp, p.assignedIpv6, p.enabled, p.lastSeenAt,
                        p.connectionStatus(Instant.now()).name()))
                .toList();

        // Topology widget: static infrastructure (Sites + Resources) plus a
        // small "live peers" overlay (recent handshakes only). Sites ordered
        // by name for stable layout across refreshes. Resources keep the same
        // ordering so the same resource always sits at the same angle.
        List<Site> siteRows = Site.<Site>list("order by name");
        Map<String, Integer> portCounts = new HashMap<>();
        // For the topology tooltip we want a compact "TCP 9100, 631"-style
        // string. Fetch protocol + transport + port per resource and assemble
        // the list in-memory; the ordering by transport+port keeps the labels
        // stable across refreshes.
        Map<String, List<String>> portLabels = new HashMap<>();
        if (!siteRows.isEmpty()) {
            @SuppressWarnings("unchecked")
            List<Object[]> pcRows = em.createQuery(
                    "select rp.resourceId, count(rp) from ResourcePort rp group by rp.resourceId",
                    Object[].class).getResultList();
            for (Object[] r : pcRows) portCounts.put((String) r[0], ((Long) r[1]).intValue());

            @SuppressWarnings("unchecked")
            List<Object[]> portRows = em.createQuery(
                    "select rp.resourceId, rp.transport, rp.port, rp.protocol "
                    + "from ResourcePort rp order by rp.resourceId, rp.transport, rp.port",
                    Object[].class).getResultList();
            for (Object[] row : portRows) {
                String resId = (String) row[0];
                String transport = ((String) row[1]).toUpperCase();
                int port = (Integer) row[2];
                String protocol = (String) row[3];
                String label = protocol == null || protocol.isBlank() || "CUSTOM".equalsIgnoreCase(protocol)
                        ? transport + " " + port
                        : protocol + " " + port;
                portLabels.computeIfAbsent(resId, k -> new ArrayList<>()).add(label);
            }
        }
        Map<String, Integer> resCountBySite = new HashMap<>();
        List<de.chriscohnen.islandr.acl.Resource> allResources =
                de.chriscohnen.islandr.acl.Resource.<de.chriscohnen.islandr.acl.Resource>list(
                        "order by siteId, name");
        for (de.chriscohnen.islandr.acl.Resource r : allResources) {
            resCountBySite.merge(r.siteId, 1, Integer::sum);
        }
        // Batch-fetch gateway peers for all sites in one query.
        Instant gatewayThreshold = Instant.now().minus(TOPOLOGY_LIVE_WINDOW);
        Set<String> gatewayIds = siteRows.stream()
                .filter(sr -> sr.gatewayPeerId != null)
                .map(sr -> sr.gatewayPeerId)
                .collect(java.util.stream.Collectors.toSet());
        Map<String, de.chriscohnen.islandr.peer.Peer> gatewayPeerById = new HashMap<>();
        if (!gatewayIds.isEmpty()) {
            de.chriscohnen.islandr.peer.Peer.<de.chriscohnen.islandr.peer.Peer>list("id in ?1", gatewayIds)
                    .forEach(p -> gatewayPeerById.put(p.id, p));
        }
        List<DashboardDto.TopologySite> topoSites = siteRows.stream()
                .map(site -> {
                    de.chriscohnen.islandr.peer.Peer gw = gatewayPeerById.get(site.gatewayPeerId);
                    Boolean gwOnline = gw == null ? null
                            : (gw.lastSeenAt != null && gw.lastSeenAt.isAfter(gatewayThreshold));
                    return new DashboardDto.TopologySite(
                            site.id, site.name, site.cidr,
                            resCountBySite.getOrDefault(site.id, 0),
                            site.gatewayPeerId,
                            gw == null ? null : gw.name,
                            gwOnline,
                            gw == null ? null : gw.primaryAddress(),
                            gw == null ? null : gw.lastSeenAt,
                            gw == null ? null : gw.lat,
                            gw == null ? null : gw.lng,
                            site.edgeHubId, site.kind, site.allCidrs());
                })
                .toList();
        int resourceOverflow = Math.max(0, allResources.size() - TOPOLOGY_RESOURCE_CAP);
        List<DashboardDto.TopologyResource> topoResources = allResources.stream()
                .limit(TOPOLOGY_RESOURCE_CAP)
                .map(r -> new DashboardDto.TopologyResource(
                        r.id, r.siteId, r.name, r.ip, r.type,
                        portLabels.getOrDefault(r.id, List.of()),
                        portCounts.getOrDefault(r.id, 0)))
                .toList();

        // topology-peer-detail-levels (Variante B, entschieden 2026-10-03):
        // connected-or-stale client peers, never a fully disconnected one —
        // tier 1/2 only draw a line where a handshake exists at all ("wo
        // kein Tunnel steht, ist auch keine Linie"). Capped at
        // TOPOLOGY_LIVE_PEER_CAP; peerStatusCounts below carries the
        // uncapped truth for tier 3's collapsed summary.
        Instant now = Instant.now();
        Instant staleThreshold = now.minus(de.chriscohnen.islandr.peer.PeerConnectionStatus.STALE_WINDOW);
        Instant connectedThreshold = now.minus(de.chriscohnen.islandr.peer.PeerConnectionStatus.CONNECTED_WINDOW);
        List<Peer> activePeers = Peer.<Peer>find(
                        "enabled = ?1 and type = 'client' and lastSeenAt is not null and lastSeenAt >= ?2 "
                                + "order by lastSeenAt desc",
                        true, staleThreshold)
                .page(0, TOPOLOGY_LIVE_PEER_CAP).list();
        Map<String, String> livePeerDnsFqdns = dns.peerDnsFqdns(activePeers);
        List<DashboardDto.TopologyLivePeer> livePeers = activePeers.stream()
                .map(p -> {
                    // Where this peer actually dials in (ADR-I-0003), not
                    // which edges it may reach something at. The diagram drew
                    // the latter until 2026-10-20, so every device with a
                    // single grant to a resource behind an edge appeared as a
                    // dot around that edge while it was in fact connected to
                    // the central hub — and when several edges qualified, one
                    // was picked by sorting the ids, which is no answer at all.
                    // A peer has one hub, and it is written on the peer.
                    String edgeHubId = p.edgeHubId;
                    return new DashboardDto.TopologyLivePeer(
                            p.id, p.name, p.type, p.assignedIp, p.assignedIpv6, p.lastSeenAt, p.deviceType,
                            livePeerDnsFqdns.get(p.id),
                            de.chriscohnen.islandr.peer.PeerConnectionStatus.of(p.lastSeenAt, now).name(),
                            p.isRoadwarrior, edgeHubId);
                })
                .toList();

        long connectedCount = Peer.count(
                "enabled = ?1 and type = 'client' and lastSeenAt is not null and lastSeenAt >= ?2",
                true, connectedThreshold);
        long staleCount = Peer.count(
                "enabled = ?1 and type = 'client' and lastSeenAt is not null and lastSeenAt >= ?2 and lastSeenAt < ?3",
                true, staleThreshold, connectedThreshold);
        long enabledClientCount = Peer.count("enabled = ?1 and type = 'client'", true);
        DashboardDto.PeerStatusCounts peerStatusCounts = new DashboardDto.PeerStatusCounts(
                connectedCount, staleCount, enabledClientCount - connectedCount - staleCount);

        List<DashboardDto.TopologyHub> topoEdgeHubs = de.chriscohnen.islandr.acl.EdgeHub.<de.chriscohnen.islandr.acl.EdgeHub>listAll()
                .stream()
                .map(e -> new DashboardDto.TopologyHub(e.id, e.name, e.enabled, e.lat, e.lng,
                        e.reportState(Instant.now())))
                .toList();

        DashboardDto.Topology topology = new DashboardDto.Topology(
                topoSites, topoResources, livePeers, peerStatusCounts, resourceOverflow,
                s == null ? null : s.wgServerEndpoint,
                s == null ? null : s.hubLocationLabel,
                s == null ? null : s.hubLat,
                s == null ? null : s.hubLon,
                topoEdgeHubs);

        FirewallState fs = FirewallState.get();
        DashboardDto.FirewallStatus firewallStatus = new DashboardDto.FirewallStatus(
                fs.lastStatus, fs.ruleCount, fs.lastOkAt, fs.stderrText);

        DashboardDto.DnsStats dnsStatsOut = dnsStatsFor(
                s != null && s.dnsResolverEnabled, dnsResolver.isRunning(), dnsStats.snapshot());

        return new DashboardDto.Response(
                new DashboardDto.PeerStats(peerTotal, peerEnabled, lastSeen24h, unmanagedPeers),
                new DashboardDto.UserStats(userTotal, userAdmins),
                new DashboardDto.RoleStats(roleTotal, rolesWithGrants),
                new DashboardDto.ResourceStats(siteTotal, resTotal, portTotal),
                setup, firewallStatus, audit, peers, topology, hostHealth.latest(), dnsStatsOut,
                trafficStatsOut(), trafficSeriesOut(), hostHealth.history(),
                dnsStats.series(TRAFFIC_SERIES_MINUTES), operations.run(Instant.now()));
    }

    /** What needs a look, on its own: an open dashboard asks for it once a minute. */
    @GET
    @Path("/operations")
    public OperationsCheck.Result operations(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        return operations.run(Instant.now());
    }

    /** Minutes the traffic mini graph covers. */
    static final int TRAFFIC_SERIES_MINUTES = 30;

    private List<DashboardDto.TrafficPoint> trafficSeriesOut() {
        return trafficWindow.series(TRAFFIC_SERIES_MINUTES).stream()
                .map(p -> new DashboardDto.TrafficPoint(p.rxBytes(), p.txBytes())).toList();
    }

    /**
     * dashboard-live-tiles: the parts of the dashboard that move on their own,
     * without the database roll-up of {@link #get} — cheap enough for the tiles
     * to poll every few seconds. All of it is in memory.
     */
    @GET
    @Path("/live")
    public DashboardDto.Live live(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        return new DashboardDto.Live(hostHealth.latest(), trafficStatsOut(), trafficSeriesOut(), hostHealth.history(),
                dnsStats.series(TRAFFIC_SERIES_MINUTES));
    }

    /** traffic-window-tile: unlike the DNS tile this is always present —
     *  every installation moves bytes, and an honest zero is an answer
     *  ("nothing in the last hour"), not a missing feature. */
    private DashboardDto.TrafficStats trafficStatsOut() {
        var snap = trafficWindow.snapshot();
        return new DashboardDto.TrafficStats(snap.rxBytes(), snap.txBytes(), snap.windowMinutes());
    }

    /**
     * dns-query-stats: no tile at all unless the resolver is both enabled in
     * Settings AND actually bound — enabled-but-not-running (a bind failure)
     * is a distinct, already-surfaced-elsewhere problem, not a reason to show
     * a permanent all-zero traffic card here. Package-private and pure so a
     * test can exercise the "running" branch without a real bound listener —
     * the real one needs CAP_NET_BIND_SERVICE for port 53, unavailable in a
     * test run (see DashboardDnsStatsTest).
     */
    static DashboardDto.DnsStats dnsStatsFor(boolean enabled, boolean running,
                                              de.chriscohnen.islandr.dns.DnsQueryStats.Snapshot snap) {
        if (!enabled || !running) return null;
        return new DashboardDto.DnsStats(snap.local(), snap.forwarded(), snap.windowMinutes());
    }

    /**
     * Uncapped resource list for a single site, fetched on demand when the
     * topology diagram's global {@link #TOPOLOGY_RESOURCE_CAP} excluded this
     * site's resources from the main payload but the operator drilled into
     * it anyway.
     */
    @GET
    @Path("/topology/site-resources/{siteId}")
    public List<DashboardDto.TopologyResource> siteResources(@Context ContainerRequestContext ctx,
                                                               @PathParam("siteId") String siteId) {
        Auth.requireAdmin(ctx);
        List<Resource> siteResources = Resource.<Resource>list("siteId = ?1 order by name", siteId);
        if (siteResources.isEmpty()) return List.of();
        List<String> resIds = siteResources.stream().map(r -> r.id).toList();

        Map<String, Integer> portCounts = new HashMap<>();
        Map<String, List<String>> portLabels = new HashMap<>();
        @SuppressWarnings("unchecked")
        List<Object[]> pcRows = em.createQuery(
                "select rp.resourceId, count(rp) from ResourcePort rp where rp.resourceId in ?1 group by rp.resourceId",
                Object[].class).setParameter(1, resIds).getResultList();
        for (Object[] r : pcRows) portCounts.put((String) r[0], ((Long) r[1]).intValue());

        @SuppressWarnings("unchecked")
        List<Object[]> portRows = em.createQuery(
                "select rp.resourceId, rp.transport, rp.port, rp.protocol "
                + "from ResourcePort rp where rp.resourceId in ?1 order by rp.resourceId, rp.transport, rp.port",
                Object[].class).setParameter(1, resIds).getResultList();
        for (Object[] row : portRows) {
            String resId = (String) row[0];
            String transport = ((String) row[1]).toUpperCase();
            int port = (Integer) row[2];
            String protocol = (String) row[3];
            String label = protocol == null || protocol.isBlank() || "CUSTOM".equalsIgnoreCase(protocol)
                    ? transport + " " + port
                    : protocol + " " + port;
            portLabels.computeIfAbsent(resId, k -> new ArrayList<>()).add(label);
        }

        return siteResources.stream()
                .map(r -> new DashboardDto.TopologyResource(
                        r.id, r.siteId, r.name, r.ip, r.type,
                        portLabels.getOrDefault(r.id, List.of()),
                        portCounts.getOrDefault(r.id, 0)))
                .toList();
    }
}
