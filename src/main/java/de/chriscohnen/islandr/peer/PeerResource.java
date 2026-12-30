package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.acl.AclResolutionService;
import de.chriscohnen.islandr.acl.EdgeHub;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.auth.Auth;
import de.chriscohnen.islandr.auth.AuthContext;
import de.chriscohnen.islandr.firewall.RulesetService;
import de.chriscohnen.islandr.network.NetworkDiagnosticsDto;
import de.chriscohnen.islandr.network.NetworkDiagnosticsService;
import de.chriscohnen.islandr.wg.WgAdapter;
import de.chriscohnen.islandr.webhook.WebhookDispatcher;
import de.chriscohnen.islandr.webhook.WebhookEventType;
import io.quarkus.panache.common.Sort;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Path("/api/v1/peers")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class PeerResource {

    @Inject PeerService peers;
    @Inject PeerScheduleService schedules;
    @Inject AuditService audit;
    @Inject WebhookDispatcher webhooks;
    @Inject RulesetService rulesets;
    @Inject WgAdapter wg;
    @Inject NetworkDiagnosticsService diag;
    @Inject AclResolutionService acl;
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "islandr.wg.interface") String wgInterface;

    @GET
    public List<PeerDto.Response> listAll(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        return Peer.<Peer>listAll(Sort.by("createdAt").descending())
                .stream().map(PeerDto.Response::from).toList();
    }

    /** Create a site peer (no user assignment). Client peers must go through
     *  {@code POST /api/v1/users/{userId}/peers} so they have an owner. */
    @POST
    public jakarta.ws.rs.core.Response createSite(@Context ContainerRequestContext ctx,
                                                   @jakarta.validation.Valid PeerDto.CreateRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        if (!"site".equals(body.resolvedType())) {
            throw new jakarta.ws.rs.BadRequestException("POST /api/v1/peers is for site peers only; use /api/v1/users/{userId}/peers for client peers");
        }
        PeerDto.CreateResponse out = peers.createForUser(null, body);
        audit.logCreate(a.principal(), "peer.create", "Peer:" + out.peer().name() + " (" + out.peer().id() + ")",
                createdDetail(out.peer()));
        rulesets.recomputeFromHook();
        return jakarta.ws.rs.core.Response
                .created(java.net.URI.create("/api/v1/peers/" + out.peer().id()))
                .entity(out).build();
    }

    @GET
    @Path("/next-ip")
    public PeerDto.NextIpResponse nextIp(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        return new PeerDto.NextIpResponse(peers.suggestNextIp());
    }

    @GET
    @Path("/next-ip6")
    public PeerDto.NextIpv6Response nextIpv6(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        return new PeerDto.NextIpv6Response(peers.suggestNextIpv6());
    }

    /**
     * Live snapshot from {@code wg show <iface> dump} — returns every peer that has
     * exchanged a handshake in the last 3 minutes. Cross-referenced with the DB so
     * the response carries the Islandr peer id, name and type alongside the wg data.
     * Unrecognised public keys (peers not in the DB) are included with id/name null.
     */
    @GET
    @Path("/live")
    public java.util.List<java.util.Map<String, Object>> livePeers(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        java.util.List<WgAdapter.PeerStatus> statuses = wg.showPeers(wgInterface);
        java.time.Instant threshold = java.time.Instant.now().minus(3, java.time.temporal.ChronoUnit.MINUTES);

        // Build a public-key → DB peer map for cross-referencing
        java.util.Map<String, Peer> byKey = Peer.<Peer>listAll().stream()
                .collect(java.util.stream.Collectors.toMap(p -> p.publicKey, p -> p, (a, b) -> a));

        return statuses.stream()
                .filter(s -> s.lastHandshake() != null && s.lastHandshake().isAfter(threshold))
                .map(s -> {
                    Peer p = byKey.get(s.publicKey());
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("publicKey", s.publicKey());
                    m.put("endpoint", s.endpoint());
                    m.put("lastHandshake", s.lastHandshake());
                    m.put("rxBytes", s.rxBytes());
                    m.put("txBytes", s.txBytes());
                    m.put("id",         p != null ? p.id         : null);
                    m.put("name",       p != null ? p.name       : null);
                    m.put("assignedIp", p != null ? p.assignedIp : null);
                    m.put("assignedIpv6", p != null ? p.assignedIpv6 : null);
                    m.put("type",       p != null ? p.type       : null);
                    // userId: which User owns this peer, null for site peers — lets the
                    // Atlas view (ADR-0025) tell which "mobile/roaming" user node is
                    // currently connected and therefore has a pingable peer right now.
                    m.put("userId",     p != null ? p.userId     : null);
                    return m;
                }).toList();
    }

    /**
     * Peers x days connection activity matrix for the dashboard heatmap (#32),
     * aggregated from {@link PeerDailyActivity} (written by {@link ActivityPoller}).
     * {@code days} defaults to 30, clamped to [1, 180] — enough for the useful
     * "recent pattern" view without the client paying for the full retention window.
     * Carries both {@code sampleHits} (connection presence) and {@code rxBytes}/
     * {@code txBytes} (traffic volume) per day — the frontend toggles which one
     * drives the heatmap's color intensity.
     */
    @GET
    @Path("/activity-heatmap")
    public PeerDto.ActivityHeatmapResponse activityHeatmap(@Context ContainerRequestContext ctx,
                                                             @jakarta.ws.rs.QueryParam("days") Integer daysParam) {
        Auth.requireAdmin(ctx);
        int numDays = daysParam == null ? 30 : Math.max(1, Math.min(180, daysParam));
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        java.time.LocalDate from = today.minusDays(numDays - 1);

        java.util.List<String> days = new java.util.ArrayList<>();
        for (java.time.LocalDate d = from; !d.isAfter(today); d = d.plusDays(1)) days.add(d.toString());

        java.util.List<PeerDailyActivity> rows =
                PeerDailyActivity.find("id.day >= ?1", from.toString()).list();
        java.util.Map<String, java.util.Map<String, PeerDailyActivity>> byPeer = new java.util.HashMap<>();
        for (PeerDailyActivity row : rows) {
            byPeer.computeIfAbsent(row.id.peerId, k -> new java.util.HashMap<>())
                    .put(row.id.day, row);
        }

        // One query for every user's name, not one per peer — a peer's own
        // naming is free-form and per-user, so "Laptop" tells an admin
        // nothing about whose device it is without this.
        java.util.Map<String, String> userNamesById = de.chriscohnen.islandr.user.User.<de.chriscohnen.islandr.user.User>listAll()
                .stream().collect(java.util.stream.Collectors.toMap(u -> u.id, u -> u.name));

        java.util.List<PeerDto.ActivityHeatmapRow> peerRows = Peer.<Peer>listAll(Sort.by("name")).stream()
                .map(p -> {
                    java.util.Map<String, PeerDailyActivity> byDay = byPeer.getOrDefault(p.id, java.util.Map.of());
                    java.util.List<Integer> sampleHits = days.stream()
                            .map(d -> byDay.containsKey(d) ? byDay.get(d).sampleHits : 0).toList();
                    java.util.List<Long> rxBytes = days.stream()
                            .map(d -> byDay.containsKey(d) ? byDay.get(d).rxBytes : 0L).toList();
                    java.util.List<Long> txBytes = days.stream()
                            .map(d -> byDay.containsKey(d) ? byDay.get(d).txBytes : 0L).toList();
                    String userName = p.userId != null ? userNamesById.get(p.userId) : null;
                    return new PeerDto.ActivityHeatmapRow(p.id, p.name, p.type, p.deviceType, sampleHits, rxBytes, txBytes, p.createdAt,
                            p.userId, userName);
                }).toList();

        return new PeerDto.ActivityHeatmapResponse(days, peerRows);
    }

    /**
     * Peers ranked by total tunnel traffic over a billing-sized window
     * (peer-traffic-ranking) — the heatmap shows a day x peer grid, good for
     * patterns, useless for "who filled this month's bandwidth cap" on a
     * metered VPS. {@code window}: "this-month" (default, and the fallback
     * for any unrecognized value — same lenient-clamp style as {@code days}
     * on the heatmap endpoint above) or "last-month", both UTC-calendar
     * months. Aggregated with a {@code GROUP BY} rather than loading every
     * day row into Java, unlike the heatmap (which needs every individual
     * day for the grid) — here only the per-peer sum matters.
     */
    @GET
    @Path("/traffic-ranking")
    public PeerDto.TrafficRankingResponse trafficRanking(@Context ContainerRequestContext ctx,
                                                           @jakarta.ws.rs.QueryParam("window") String windowParam) {
        Auth.requireAdmin(ctx);
        return peers.trafficRanking(windowParam, null);
    }

    @GET
    @Path("/wg-import-preview")
    public java.util.List<PeerDto.WgImportCandidate> wgImportPreview(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        return peers.wgImportPreview();
    }

    /**
     * The managed peers as {@code [Peer]} blocks for the server config. A
     * download rather than a file write: Islandr's sudo covers {@code nft} and
     * {@code wg}, not {@code /etc/wireguard} (ADR-0011), and the whole point of
     * leaving that file alone is that Islandr is removable. The export is what
     * makes removal survivable — append the blocks and the tunnel outlives the
     * service. Audited, because the response carries preshared keys.
     */
    @GET
    @Path("/wg-conf-export")
    @Produces(MediaType.TEXT_PLAIN)
    public Response wgConfExport(@Context ContainerRequestContext ctx) {
        AuthContext a = Auth.requireAdmin(ctx);
        String body = peers.exportPeersAsWgConf();
        audit.logEvent(a.principal(), "peer.wg-conf-export", wgInterface,
                Map.of("bytes", body.length()));
        return Response.ok(body)
                .header("Content-Disposition",
                        "attachment; filename=\"" + wgInterface + "-islandr-peers.conf\"")
                .build();
    }

    @POST
    @Path("/wg-import")
    public java.util.List<PeerDto.WgImportResult> wgImport(@Context ContainerRequestContext ctx,
                                                            @jakarta.validation.Valid PeerDto.WgImportRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        var results = peers.wgImport(body.peers());
        long imported = results.stream().filter(r -> "imported".equals(r.status())).count();
        if (imported > 0) {
            audit.logCreate(a.principal(), "peer.wg-import", wgInterface,
                    Map.of("imported", imported, "skipped", results.size() - imported));
            rulesets.recomputeFromHook();
        }
        return results;
    }

    @GET
    @Path("/{id}")
    public PeerDto.Response get(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        Auth.requireAdmin(ctx);
        Peer p = Peer.findById(id);
        if (p == null) throw new NotFoundException("peer not found: " + id);
        return PeerDto.Response.from(p);
    }

    @GET
    @Path("/{id}/reachable-edges")
    public PeerDto.ReachableEdges reachableEdges(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        Auth.requireAdmin(ctx);
        Peer p = Peer.findById(id);
        if (p == null) throw new NotFoundException("peer not found: " + id);
        List<String> ids = acl.reachableEdgeHubIdsForPeer(p).stream().sorted().toList();
        if (ids.isEmpty()) return new PeerDto.ReachableEdges(List.of(), List.of());
        Map<String, String> namesById = new LinkedHashMap<>();
        for (EdgeHub e : EdgeHub.<EdgeHub>list("id in ?1", ids)) namesById.put(e.id, e.name);
        List<String> names = ids.stream().map(namesById::get).toList();
        return new PeerDto.ReachableEdges(ids, names);
    }

    @GET
    @Path("/{id}/conf")
    public PeerDto.CreateResponse reshowConf(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        Auth.requireAdmin(ctx);
        return peers.reshow(id);
    }

    @PUT
    @Path("/{id}")
    public PeerDto.CreateResponse update(@Context ContainerRequestContext ctx,
                                         @PathParam("id") String id,
                                         @jakarta.validation.Valid PeerDto.UpdateRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        Peer before = Peer.findById(id);
        Map<String, Object> beforeMap = before == null ? null : peerMutableSnapshot(before);
        String hubBefore = before == null ? null : before.edgeHubId;
        PeerDto.CreateResponse out = peers.update(id, body);
        Map<String, Object> afterMap = new LinkedHashMap<>();
        afterMap.put("name", out.peer().name());
        afterMap.put("assignedIp", out.peer().assignedIp());
        afterMap.put("assignedIpv6", out.peer().assignedIpv6());
        afterMap.put("siteAllowedCidrs", out.peer().siteAllowedCidrs() == null ? "" : out.peer().siteAllowedCidrs());
        // Reassigning the owner changes what the peer may reach, so the audit
        // trail has to show it — not just the name and address.
        afterMap.put("userId", out.peer().userId() == null ? "" : out.peer().userId());
        audit.logUpdate(a.principal(), "peer.update", "Peer:" + out.peer().name() + " (" + id + ")", beforeMap, afterMap);
        if (!java.util.Objects.equals(hubBefore, out.peer().edgeHubId())) auditHubMove(a, hubBefore, out.peer());
        rulesets.recomputeFromHook();
        return out;
    }

    /**
     * Generate a fresh WireGuard keypair for this peer, replacing the old one
     * on the hub immediately (issue #46 — lets an admin respond to a
     * suspected compromise by rotating instead of delete+recreate). Returns
     * the new private key once, like peer creation — under retention mode
     * "never" there is no way to retrieve it again afterwards.
     */
    @POST
    @Path("/{id}/rotate-key")
    public PeerDto.CreateResponse rotateKey(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        AuthContext a = Auth.requireAdmin(ctx);
        Peer before = Peer.findById(id);
        String oldKey = before == null ? null : before.publicKey;
        PeerDto.CreateResponse out = peers.rotateAdminKey(id);
        audit.logUpdate(a.principal(), "peer.admin_key_rotate",
                "Peer:" + out.peer().name() + " (" + id + ")",
                Map.of("publicKey", oldKey == null ? "" : oldKey),
                Map.of("publicKey", out.peer().publicKey()));
        rulesets.recomputeFromHook();
        return out;
    }

    /**
     * Read the preshared key for this peer from the live wg interface and store it.
     * Returns 200 with {"imported": true} when a PSK was found and saved,
     * or {"imported": false} when the peer has no PSK in wg.
     * Returns 404 if the peer is not found in the DB, 409 if the peer already
     * has a PSK stored (use the edit form to rotate/remove it explicitly).
     */
    /**
     * peer-hub-move-to-edge: move a central-hub peer to an edge hub. The only
     * direction that exists — see {@code PeerService.moveToHub} for why the
     * others are refused rather than merely unimplemented.
     *
     * <p>The device needs its configuration again afterwards: endpoint, server
     * key, routed networks and resolver all change. The key pair does not, so
     * the existing one keeps working once the new {@code [Peer]} block is in
     * place.
     */
    @POST
    @Path("/{id}/hub")
    public PeerDto.Response moveHub(@Context ContainerRequestContext ctx, @PathParam("id") String id,
                                     PeerDto.MoveHubRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        Peer before = Peer.findById(id);
        String from = before == null ? null : before.edgeHubId;
        PeerDto.Response out = peers.moveToHub(id, body == null ? null : body.edgeHubId());
        auditHubMove(a, from, out);
        // The peer leaves the hub's ruleset with the move (edge-drift-exclusion).
        rulesets.recomputeFromHook();
        return out;
    }

    /** The same entry whichever way the move was made; a gateway's networks moved with it (BR-045). */
    private void auditHubMove(AuthContext a, String from, PeerDto.Response peer) {
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("edgeHubId", peer.edgeHubId() == null ? "" : peer.edgeHubId());
        List<String> networks = Site.<Site>list("gatewayPeerId = ?1 order by name", peer.id()).stream()
                .map(s -> s.name).toList();
        if (!networks.isEmpty()) after.put("networks", String.join(", ", networks));
        audit.logUpdate(a.principal(), "peer.hub_move", "Peer:" + peer.name() + " (" + peer.id() + ")",
                Map.of("edgeHubId", from == null ? "" : from), after);
    }

    @POST
    @Path("/{id}/psk/sync-from-wg")
    @jakarta.transaction.Transactional
    public Response syncPskFromWg(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        AuthContext a = Auth.requireAdmin(ctx);
        Peer peer = Peer.findById(id);
        if (peer == null) throw new NotFoundException("peer not found: " + id);
        if (peer.presharedKey != null) {
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", "PSK already set — use rotate/remove in the edit form"))
                    .build();
        }
        WgAdapter.PeerStatus status = wg.showPeers(wgInterface).stream()
                .filter(s -> peer.publicKey.equals(s.publicKey()))
                .findFirst().orElse(null);
        if (status == null || status.presharedKey() == null) {
            return Response.ok(Map.of("imported", false)).build();
        }
        peer.presharedKey = status.presharedKey();
        peer.updatedAt = java.time.Instant.now();
        // wg already has the PSK — no need to call setPeer again
        audit.logUpdate(a.principal(), "peer.psk-sync", "Peer:" + peer.name + " (" + id + ")", null, null);
        return Response.ok(Map.of("imported", true)).build();
    }

    @PUT
    @Path("/{id}/enabled")
    public PeerDto.Response setEnabled(@Context ContainerRequestContext ctx,
                                       @PathParam("id") String id,
                                       PeerDto.EnabledRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        PeerDto.Response p = peers.setEnabled(id, body.enabled());
        String action = body.enabled() ? "peer.enable" : "peer.disable";
        Map<String, Object> detail = PeerAudit.detail(p);
        // reason is optional, admin-supplied context (e.g. "leave cover") —
        // audit-log-only, never persisted on the peer itself (#47).
        if (body.reason() != null && !body.reason().isBlank()) detail.put("reason", body.reason());
        audit.logEvent(a.principal(), action, "Peer:" + p.name() + " (" + id + ")", detail);
        webhooks.publish(body.enabled() ? WebhookEventType.PEER_ENABLED : WebhookEventType.PEER_DISABLED,
                a.principal(), "Peer:" + id, Map.of("peerId", id, "name", p.name()));
        rulesets.recomputeFromHook();
        return p;
    }

    /** Every peer's schedule (#47) — for the peers list's schedule indicator,
     *  fetched once instead of per-row. */
    @GET
    @Path("/schedules")
    public List<PeerScheduleDto.Response> listSchedules(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        return schedules.list();
    }

    /** This peer's recurring schedule, if any (#47) — 404 when none is set. */
    @GET
    @Path("/{id}/schedule")
    public Response getSchedule(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        Auth.requireAdmin(ctx);
        PeerScheduleDto.Response s = schedules.find(id);
        return s == null ? Response.status(Response.Status.NOT_FOUND).build() : Response.ok(s).build();
    }

    /** Recurring weekly enable window for this peer (#47). Upsert — creates or
     *  replaces the peer's single schedule row. Does not itself change
     *  {@code enabled}; PeerScheduleJob picks up the effect on its next tick
     *  (up to ~60s lag), avoiding duplicated flip-decision logic here. */
    @PUT
    @Path("/{id}/schedule")
    public PeerScheduleDto.Response setSchedule(@Context ContainerRequestContext ctx,
                                                 @PathParam("id") String id,
                                                 @jakarta.validation.Valid PeerScheduleDto.Request body) {
        AuthContext a = Auth.requireAdmin(ctx);
        PeerScheduleDto.Response before = schedules.find(id);
        PeerScheduleDto.Response after = schedules.upsert(id, body);
        Peer peer = Peer.findById(id);
        String peerName = peer != null ? peer.name : id;
        if (before == null) {
            audit.logCreate(a.principal(), "peer.schedule.create", "Peer:" + peerName + " (" + id + ")",
                    Map.of("weekdayMask", after.weekdayMask(), "activeFrom", after.activeFrom().toString(),
                            "activeTo", after.activeTo().toString()));
        } else {
            audit.logUpdate(a.principal(), "peer.schedule.update", "Peer:" + peerName + " (" + id + ")",
                    Map.of("weekdayMask", before.weekdayMask(), "activeFrom", before.activeFrom().toString(),
                            "activeTo", before.activeTo().toString()),
                    Map.of("weekdayMask", after.weekdayMask(), "activeFrom", after.activeFrom().toString(),
                            "activeTo", after.activeTo().toString()));
        }
        return after;
    }

    /** Removes this peer's recurring schedule, if any. Leaves {@code enabled}
     *  untouched — no surprise re-enable on delete (#47); an admin toggles
     *  manually afterward if that's what's wanted. */
    @DELETE
    @Path("/{id}/schedule")
    public Response deleteSchedule(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        AuthContext a = Auth.requireAdmin(ctx);
        PeerScheduleDto.Response before = schedules.find(id);
        schedules.remove(id);
        if (before != null) {
            Peer peer = Peer.findById(id);
            String peerName = peer != null ? peer.name : id;
            audit.logDelete(a.principal(), "peer.schedule.delete", "Peer:" + peerName + " (" + id + ")",
                    Map.of("weekdayMask", before.weekdayMask(), "activeFrom", before.activeFrom().toString(),
                            "activeTo", before.activeTo().toString()));
        }
        return Response.noContent().build();
    }

    @DELETE
    @Path("/{id}")
    public Response delete(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        AuthContext a = Auth.requireAdmin(ctx);
        Peer before = Peer.findById(id);
        Map<String, Object> beforeMap = before == null ? null : peerSnapshot(before);
        peers.delete(id);
        String peerName = before != null ? before.name : id;
        audit.logDelete(a.principal(), "peer.delete", "Peer:" + peerName + " (" + id + ")", beforeMap);
        rulesets.recomputeFromHook();
        return Response.noContent().build();
    }

    // ── network diagnostics (ADR-0025) — pinging a site's gateway peer directly ──
    // Distinct from ResourceResource's ping: this tests the tunnel itself (the
    // peer's own WireGuard IP), not a resource behind it. Target is always an
    // existing Peer (R-181, never a free-text address).

    @POST
    @Path("/{id}/diagnostics/ping")
    public NetworkDiagnosticsDto.PingResponse ping(
            @Context ContainerRequestContext ctx, @PathParam("id") String id) {
        AuthContext a = Auth.requireAdmin(ctx);
        Peer peer = requirePeer(id);
        return diag.ping("peer:" + id, a.principal(), "Peer:" + peer.name + " (" + id + ")",
                id, peer.name, peer.primaryAddress(), diagnosticsPath(peer));
    }

    @POST
    @Path("/{id}/diagnostics/tracepath")
    public NetworkDiagnosticsDto.TracepathResponse tracepath(
            @Context ContainerRequestContext ctx, @PathParam("id") String id) {
        AuthContext a = Auth.requireAdmin(ctx);
        Peer peer = requirePeer(id);
        return diag.tracepath("peer:" + id, a.principal(), "Peer:" + peer.name + " (" + id + ")",
                id, peer.name, peer.primaryAddress(), diagnosticsPath(peer));
    }

    @POST
    @Path("/{id}/diagnostics/mtr")
    public NetworkDiagnosticsDto.MtrResponse mtr(
            @Context ContainerRequestContext ctx, @PathParam("id") String id) {
        AuthContext a = Auth.requireAdmin(ctx);
        Peer peer = requirePeer(id);
        return diag.mtr("peer:" + id, a.principal(), "Peer:" + peer.name + " (" + id + ")",
                id, peer.name, peer.primaryAddress(), diagnosticsPath(peer));
    }

    /** hub → the peer itself — no further hop, since the peer *is* the probe target here. */
    private static List<NetworkDiagnosticsDto.PathHop> diagnosticsPath(Peer peer) {
        return List.of(
                new NetworkDiagnosticsDto.PathHop("hub", null, "Hub", null),
                new NetworkDiagnosticsDto.PathHop("peer", peer.id, peer.name, peer.primaryAddress()));
    }

    private Peer requirePeer(String id) {
        Peer p = Peer.findById(id);
        if (p == null) throw new NotFoundException("peer not found: " + id);
        return p;
    }

    /** What the audit log says about a peer that was just created. */
    static Map<String, Object> createdDetail(PeerDto.Response p) {
        Map<String, Object> m = PeerAudit.detail(p);
        m.put("type", p.type());
        m.put("siteAllowedCidrs", p.siteAllowedCidrs() == null ? "" : p.siteAllowedCidrs());
        m.put("publicKey", p.publicKey());
        return m;
    }

    /** Full snapshot for create/delete audit — captures every relevant field. */
    static Map<String, Object> peerSnapshot(Peer p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", p.name);
        m.put("userId", p.userId);
        m.put("assignedIp", p.assignedIp);
        m.put("assignedIpv6", p.assignedIpv6);
        m.put("type", p.type);
        m.put("siteAllowedCidrs", p.siteAllowedCidrs == null ? "" : p.siteAllowedCidrs);
        m.put("enabled", p.enabled);
        m.put("publicKey", p.publicKey);
        return m;
    }

    /** Snapshot of only the mutable fields touched by PUT /{id}.
     *  Keeping the same key-set in before/after lets AuditDiff show a clean diff. */
    static Map<String, Object> peerMutableSnapshot(Peer p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", p.name);
        m.put("assignedIp", p.assignedIp);
        m.put("assignedIpv6", p.assignedIpv6);
        m.put("siteAllowedCidrs", p.siteAllowedCidrs == null ? "" : p.siteAllowedCidrs);
        m.put("userId", p.userId == null ? "" : p.userId);
        return m;
    }
}
