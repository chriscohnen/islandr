package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.auth.Auth;
import de.chriscohnen.islandr.auth.AuthContext;
import de.chriscohnen.islandr.dashboard.DashboardDto;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.peer.PeerConnectionStatus;
import de.chriscohnen.islandr.settings.SettingsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Returns all resources the authenticated user has access to, with only
 * the ports their role grants expose. Used by the self-service portal to
 * show "what can I reach?". Admins can impersonate any user via ?userId=.
 */
@ApplicationScoped
@Path("/api/v1/acl/my-resources")
@Produces(MediaType.APPLICATION_JSON)
public class MyAccessResource {

    @Inject SettingsService settings;
    @Inject AclResolutionService resolution;

    @GET
    public ResourceDto.MyAccessResponse myResources(
            @Context ContainerRequestContext ctx,
            @QueryParam("userId") String userIdParam) {
        // The portal-level flags travel with the user's own payload because end
        // users cannot read the admin-only /settings endpoint (design 2026-06-28).
        return new ResourceDto.MyAccessResponse(
                settings.get().ironRdpEnabled,
                settings.get().peerSelfShareEnabled,
                resolveResources(ctx, userIdParam));
    }

    /** Gateway counts as reachable if it handshook this recently — same window
     *  as the admin dashboard's topology (DashboardResource.TOPOLOGY_LIVE_WINDOW). */
    private static final Duration TOPOLOGY_LIVE_WINDOW = Duration.ofMinutes(5);

    /**
     * Portal-scoped topology (#43): reuses the exact same ACL resolution as
     * {@link #myResources} — a network/site appears here if and only if the
     * user has at least one resource grant in it (concrete or type-grant);
     * a network with zero grants is entirely absent, not just grayed out
     * (2026-08-04 scope clarification on the issue). Reuses the admin
     * dashboard's {@code DashboardDto.Topology} shape so the frontend can
     * feed the very same {@code TopologyDiagram.js}/{@code TopologyWorldMap.js}
     * components — but with the Admin-only technical fields (CIDR, gateway's
     * own tunnel IP, raw handshake timestamp) nulled out. Those components
     * already null-guard on missing data class fields; the `portal` prop
     * added there swaps the remaining Admin-worded fallback text.
     */
    @GET
    @Path("/topology")
    public DashboardDto.Topology topology(
            @Context ContainerRequestContext ctx,
            @QueryParam("userId") String userIdParam) {
        List<ResourceDto.MyAccessResource> granted = resolveResources(ctx, userIdParam);

        Map<String, List<ResourceDto.MyAccessResource>> bySite = granted.stream()
                .collect(Collectors.groupingBy(ResourceDto.MyAccessResource::siteId));

        List<Site> sites = bySite.isEmpty()
                ? List.of()
                : Site.<Site>list("id in ?1 order by name", bySite.keySet());

        Set<String> gatewayIds = sites.stream()
                .map(s -> s.gatewayPeerId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Instant gatewayThreshold = Instant.now().minus(TOPOLOGY_LIVE_WINDOW);
        Map<String, Peer> gatewayPeerById = new HashMap<>();
        if (!gatewayIds.isEmpty()) {
            Peer.<Peer>list("id in ?1", gatewayIds).forEach(p -> gatewayPeerById.put(p.id, p));
        }

        List<DashboardDto.TopologySite> topoSites = sites.stream().map(site -> {
            Peer gw = gatewayPeerById.get(site.gatewayPeerId);
            Boolean gwOnline = gw == null ? null
                    : (gw.lastSeenAt != null && gw.lastSeenAt.isAfter(gatewayThreshold));
            return new DashboardDto.TopologySite(
                    site.id, site.name,
                    null, // cidr — never shown to end users (CLAUDE.md Portal register)
                    bySite.get(site.id).size(),
                    site.gatewayPeerId,
                    gw == null ? null : gw.name,
                    gwOnline,
                    null, // gatewayIp — Admin-technical detail, not "is it reachable"
                    null, // gatewayLastSeenAt — ditto; portal shows connected/disconnected only
                    gw == null ? null : gw.lat,
                    gw == null ? null : gw.lng,
                    site.edgeHubId, site.kind,
                    null); // cidrs — same: never shown to end users
        }).toList();

        List<DashboardDto.TopologyResource> topoResources = granted.stream()
                .map(r -> new DashboardDto.TopologyResource(
                        r.id(), r.siteId(), r.name(), r.ip(), r.type(),
                        r.grantedPorts().stream().map(MyAccessResource::portLabel).toList(),
                        r.grantedPorts().size()))
                .toList();

        List<Peer> devices = ownDevices(userIdOf(ctx, userIdParam));
        Instant now = Instant.now();
        List<DashboardDto.TopologyLivePeer> topoDevices = devices.stream()
                .map(p -> new DashboardDto.TopologyLivePeer(
                        p.id, p.name, p.type,
                        null, null, // the addresses — the device list has them; here the line says "connected" or not
                        p.lastSeenAt, p.deviceType,
                        null, // dnsFqdn — ditto
                        portalStatus(p, now).name(),
                        p.isRoadwarrior, p.edgeHubId))
                .toList();

        // Only the edge hubs these networks hang from or these devices dial: a location behind
        // which the user has nothing is as absent as a network without a grant.
        Set<String> edgeHubIds = Stream.concat(
                        sites.stream().map(s -> s.edgeHubId), devices.stream().map(p -> p.edgeHubId))
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        List<DashboardDto.TopologyHub> topoEdgeHubs = EdgeHub.<EdgeHub>listAll().stream()
                .filter(e -> edgeHubIds.contains(e.id))
                .map(e -> new DashboardDto.TopologyHub(e.id, e.name, e.enabled, e.lat, e.lng, null))
                .toList();

        return new DashboardDto.Topology(
                topoSites, topoResources, topoDevices,
                null, // peerStatusCounts — sizes the admin's detail tiers; a handful of devices needs none
                0,
                null, // hubEndpoint — Admin-technical, and the portal hub node is decorative only
                settings.get().hubLocationLabel,
                settings.get().hubLat,
                settings.get().hubLon,
                topoEdgeHubs);
    }

    /** What "My access" lists and what can connect at all: not switched off, not removed by its owner. */
    private static List<Peer> ownDevices(String userId) {
        return userId == null ? List.of() : Peer.list(
                "userId = ?1 and type = 'client' and enabled = true and deletionRequestedAt is null order by name", userId);
    }

    /** Two states for the owner of a device. "Stale" is the admin's word for a tunnel that went quiet. */
    private static PeerConnectionStatus portalStatus(Peer p, Instant now) {
        return PeerConnectionStatus.of(p.lastSeenAt, now) == PeerConnectionStatus.CONNECTED
                ? PeerConnectionStatus.CONNECTED : PeerConnectionStatus.DISCONNECTED;
    }

    /** No automatic background poll (deliberate, see TASK.md) — a probe
     *  happens only when this endpoint is actually called, so the timeout can
     *  afford to be a real connect attempt rather than a snap judgement. */
    private static final Duration REACHABILITY_TIMEOUT = Duration.ofSeconds(2);

    @GET
    @Path("/{id}/reachable")
    public ResourceDto.ReachabilityView reachable(
            @Context ContainerRequestContext ctx,
            @PathParam("id") String resourceId,
            @QueryParam("userId") String userIdParam) {
        ResourceDto.MyAccessResource resource = resolveResources(ctx, userIdParam).stream()
                .filter(r -> r.id().equals(resourceId))
                .findFirst()
                // Same posture as a missing job in PortScanResource: a resource
                // this user has no grant for must not be distinguishable from
                // one that does not exist at all.
                .orElseThrow(() -> new NotFoundException("resource not found: " + resourceId));

        // Any granted TCP port answers "is the host up" well enough — this is
        // a liveness check, not a per-port scan. UDP-only grants have nothing
        // a connect() can test (PortScanner's own limitation, ADR-0011).
        Optional<ResourceDto.MyAccessPort> probePort = resource.grantedPorts().stream()
                .filter(p -> !"udp".equalsIgnoreCase(p.transport()))
                .filter(p -> p.port() != 0) // 0 = "all ports" wildcard, not itself connectable
                .min(Comparator.comparingInt(ResourceDto.MyAccessPort::port));
        if (probePort.isEmpty()) return new ResourceDto.ReachabilityView(null, null);

        Optional<Integer> latencyMs = ReachabilityProbe.probe(resource.ip(), probePort.get().port(), REACHABILITY_TIMEOUT);
        return latencyMs.map(ms -> new ResourceDto.ReachabilityView(true, ms))
                .orElse(new ResourceDto.ReachabilityView(false, null));
    }

    private static String portLabel(ResourceDto.MyAccessPort p) {
        String transport = p.transport() == null ? "" : p.transport().toUpperCase();
        String protocol = p.protocol();
        return protocol == null || protocol.isBlank() || "CUSTOM".equalsIgnoreCase(protocol)
                ? transport + " " + p.port()
                : protocol + " " + p.port();
    }

    private List<ResourceDto.MyAccessResource> resolveResources(
            ContainerRequestContext ctx,
            String userIdParam) {
        String userId = userIdOf(ctx, userIdParam);
        return userId == null ? List.of() : resolution.resolveMyAccess(userId);
    }

    /**
     * Whose view this is. Admins may request it for any user to preview what they see, everybody
     * else only sees their own. Null for the local ENV admin, who has no user record.
     */
    private static String userIdOf(ContainerRequestContext ctx, String userIdParam) {
        AuthContext a = Auth.require(ctx);
        if (userIdParam != null && !userIdParam.isBlank()) {
            Auth.requireAdmin(ctx);
            return userIdParam;
        }
        return a.userId();
    }
}
