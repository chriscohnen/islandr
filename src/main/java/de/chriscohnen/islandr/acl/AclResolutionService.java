package de.chriscohnen.islandr.acl;

import io.quarkus.panache.common.Sort;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared ACL resolution: which roles a user belongs to, and which resources
 * those roles grant access to. Used by both the self-service portal
 * ({@link MyAccessResource}) and the admin Atlas view ({@link AtlasResource}) —
 * the two need different shapes of the same underlying grant data (merged
 * per-resource for the portal, kept per-role for Atlas's per-role edges), so
 * only the role-resolution step and the portal's own merged view live here;
 * Atlas's per-role edge-building logic lives in {@code buildAtlasGraph}.
 */
@ApplicationScoped
public class AclResolutionService {

    @PersistenceContext EntityManager em;
    @jakarta.inject.Inject de.chriscohnen.islandr.settings.SettingsService settingsSvc;
    @jakarta.inject.Inject de.chriscohnen.islandr.dns.DnsQueryHandler dns;

    /** Roles a user belongs to: explicit memberships plus every auto_all role
     *  (Everyone), which includes all users implicitly (ADR-0013). */
    @SuppressWarnings("unchecked")
    public List<String> resolveRoleIds(String userId) {
        return em.createNativeQuery(
                        "SELECT role_id FROM user_roles WHERE user_id = ?1 "
                                + "UNION SELECT id FROM roles WHERE auto_all = 1")
                .setParameter(1, userId)
                .getResultList();
    }

    /**
     * Single-port access check — the authority behind the browser-RDP gate
     * ({@link RdpGrantService}), and the same rules the ruleset and the portal
     * resolve by: concrete role grants, type grants, network grants and direct
     * user grants, over the roles {@link #resolveRoleIds} returns.
     *
     * <p>Living here rather than in {@code RdpGrantService} is the point: the
     * gate used to join {@code user_roles} itself and so missed the automatic
     * "Everyone" role (auto_all, ADR-0013), refusing sessions the firewall and
     * the portal both allowed (R-171). One resolver, one answer.
     */
    public boolean hasPortAccess(String userId, String resourceId, String portId) {
        if (userId == null || resourceId == null || portId == null) return false;
        List<String> roleIds = resolveRoleIds(userId);
        if (!roleIds.isEmpty()) {
            if (count("SELECT COUNT(*) FROM role_resource_grants g " +
                    "WHERE g.role_id IN ?1 AND g.resource_id = ?2 " +
                    "AND (g.all_ports = TRUE OR EXISTS (" +
                    "  SELECT 1 FROM role_resource_grant_ports rgp " +
                    "  WHERE rgp.grant_id = g.id AND rgp.port_id = ?3" +
                    "))", roleIds, resourceId, portId)) return true;

            // Type and network grants are always all-ports (ADR-0022, ADR-0029),
            // so a matching resource is enough — no port-level check.
            if (count("SELECT COUNT(*) FROM role_resource_type_grants g " +
                    "JOIN resources r ON r.id = ?2 AND r.site_id = g.site_id AND r.type = g.resource_type " +
                    "WHERE g.role_id IN ?1", roleIds, resourceId, null)) return true;

            if (count("SELECT COUNT(*) FROM role_network_grants g " +
                    "JOIN resources r ON r.id = ?2 AND r.site_id = g.site_id " +
                    "WHERE g.role_id IN ?1", roleIds, resourceId, null)) return true;
        }

        // Direct user grants (ADR-0024) name the user, so they bypass roles. Their
        // deadline counts here as it does in RuleBuilder, not only once
        // UserGrantExpiryJob has removed the row.
        UserResourceGrant direct = UserResourceGrant.findByUserResource(userId, resourceId);
        if (direct == null || (direct.validUntil != null && !direct.validUntil.isAfter(Instant.now()))) return false;
        return direct.allPorts || ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM user_resource_grant_ports WHERE grant_id = ?1 AND port_id = ?2")
                .setParameter(1, direct.id).setParameter(2, portId)
                .getSingleResult()).intValue() > 0;
    }

    /**
     * Every {@link EdgeHub} that holds resources a user may reach: the user
     * has an effective grant (role, type, network or direct) on a resource in
     * one of the sites that hub serves. No field and no assignment UI — this
     * walks the same four grant tables {@link #hasPortAccess} does, resolved
     * to {@code site_id} instead of to one resource/port.
     *
     * <p>Named for what it answers. The decision of 2026-10-02 called this a
     * peer's "home" and derived attachment from it; ADR-I-0003 separated the
     * two, and attachment now lives in {@code Peer.edgeHubId}. What remains
     * here is the right question for the edge's rendered plan and for PSK
     * exposure: which edges may legitimately serve this user at all.
     *
     * <p>Empty means the user may reach nothing behind any edge. That is an
     * answer, not a gap — and it says nothing about where their peers dial.
     */
    @SuppressWarnings("unchecked")
    public Set<String> reachableEdgeHubIdsForUser(String userId) {
        if (userId == null) return Set.of();
        Set<String> siteIds = new HashSet<>();
        List<String> roleIds = resolveRoleIds(userId);
        if (!roleIds.isEmpty()) {
            siteIds.addAll(em.createNativeQuery(
                            "SELECT DISTINCT r.site_id FROM role_resource_grants g "
                                    + "JOIN resources r ON r.id = g.resource_id WHERE g.role_id IN ?1")
                    .setParameter(1, roleIds).getResultList());
            siteIds.addAll(em.createNativeQuery(
                            "SELECT DISTINCT site_id FROM role_resource_type_grants WHERE role_id IN ?1")
                    .setParameter(1, roleIds).getResultList());
            siteIds.addAll(em.createNativeQuery(
                            "SELECT DISTINCT site_id FROM role_network_grants WHERE role_id IN ?1")
                    .setParameter(1, roleIds).getResultList());
        }
        // Direct user grants (ADR-0024) bypass roles, same as hasPortAccess.
        siteIds.addAll(em.createNativeQuery(
                        "SELECT DISTINCT r.site_id FROM user_resource_grants g "
                                + "JOIN resources r ON r.id = g.resource_id WHERE g.user_id = ?1")
                .setParameter(1, userId).getResultList());
        if (siteIds.isEmpty()) return Set.of();
        List<String> edgeHubIds = em.createNativeQuery(
                        "SELECT DISTINCT edge_hub_id FROM sites WHERE id IN ?1 AND edge_hub_id IS NOT NULL")
                .setParameter(1, siteIds).getResultList();
        return new HashSet<>(edgeHubIds);
    }

    /**
     * Every {@link EdgeHub} that holds resources a given peer may reach —
     * {@link #reachableEdgeHubIdsForUser} for a client peer owned by a user;
     * for a site-type peer, every edge hub whose {@code sites.gateway_peer_id}
     * points at it directly (no grant derivation needed, it <em>is</em> the
     * site's router). A peer with neither (unowned client, e.g. a
     * not-yet-claimed import) reaches no edge.
     *
     * <p><b>This does not say where the peer dials in.</b> That is
     * {@code Peer.edgeHubId}, a stored field set once at creation
     * (ADR-I-0003). Reach and attachment were one thing in the model this
     * method was written for, and conflating them drew live peers at the
     * wrong node on the topology and would have cut working central-hub
     * access in the drift reconciler.
     */
    public Set<String> reachableEdgeHubIdsForPeer(de.chriscohnen.islandr.peer.Peer peer) {
        if (peer.isSite()) {
            Set<String> ids = new HashSet<>();
            for (Site s : Site.<Site>list("gatewayPeerId", peer.id)) {
                if (s.edgeHubId != null) ids.add(s.edgeHubId);
            }
            return ids;
        }
        return reachableEdgeHubIdsForUser(peer.userId);
    }

    private boolean count(String sql, Object first, String resourceId, String portId) {
        var q = em.createNativeQuery(sql).setParameter(1, first).setParameter(2, resourceId);
        if (portId != null) q.setParameter(3, portId);
        @SuppressWarnings("unchecked")
        List<Number> rows = q.getResultList();
        return !rows.isEmpty() && rows.get(0) != null && rows.get(0).intValue() > 0;
    }

    /** Effective per-resource access for the self-service portal — merged
     *  across all of the user's roles, all-ports wins. Moved here verbatim
     *  from {@code MyAccessResource.resolveResources}. */
    public List<ResourceDto.MyAccessResource> resolveMyAccess(String userId) {
        List<String> roleIds = resolveRoleIds(userId);
        if (roleIds.isEmpty()) return List.of();

        @SuppressWarnings("unchecked")
        List<Object[]> grantRows = em.createNativeQuery(
                        "SELECT id, resource_id, all_ports FROM role_resource_grants WHERE role_id IN ?1")
                .setParameter(1, roleIds)
                .getResultList();

        @SuppressWarnings("unchecked")
        List<String> typeGrantResourceIds = em.createNativeQuery(
                        "SELECT r.id FROM resources r " +
                        "JOIN role_resource_type_grants g ON g.site_id = r.site_id AND g.resource_type = r.type " +
                        "WHERE g.role_id IN ?1")
                .setParameter(1, roleIds)
                .getResultList();

        // Network grants (#78, ADR-0029): every resource in a network-granted
        // site is reachable, regardless of type — same union pattern as
        // type-grant resolution above, just scoped by site alone.
        @SuppressWarnings("unchecked")
        List<String> networkGrantResourceIds = em.createNativeQuery(
                        "SELECT r.id FROM resources r " +
                        "JOIN role_network_grants g ON g.site_id = r.site_id " +
                        "WHERE g.role_id IN ?1")
                .setParameter(1, roleIds)
                .getResultList();

        // Direct user grants (ADR-0024) — bypass the role model entirely,
        // so they're keyed on userId directly, not roleIds.
        @SuppressWarnings("unchecked")
        List<Object[]> userGrantRows = em.createNativeQuery(
                        "SELECT id, resource_id, all_ports FROM user_resource_grants WHERE user_id = ?1")
                .setParameter(1, userId)
                .getResultList();

        if (grantRows.isEmpty() && typeGrantResourceIds.isEmpty() && userGrantRows.isEmpty()
                && networkGrantResourceIds.isEmpty()) return List.of();

        Set<String> grantIds = new HashSet<>();
        for (Object[] row : grantRows) if (!(Boolean) row[2]) grantIds.add((String) row[0]);

        Map<String, Set<String>> portsByGrant = new HashMap<>();
        if (!grantIds.isEmpty()) {
            @SuppressWarnings("unchecked")
            List<Object[]> portRows = em.createNativeQuery(
                            "SELECT grant_id, port_id FROM role_resource_grant_ports WHERE grant_id IN ?1")
                    .setParameter(1, grantIds)
                    .getResultList();
            for (Object[] r : portRows) {
                portsByGrant.computeIfAbsent((String) r[0], k -> new HashSet<>()).add((String) r[1]);
            }
        }

        Set<String> userGrantIds = new HashSet<>();
        for (Object[] row : userGrantRows) if (!(Boolean) row[2]) userGrantIds.add((String) row[0]);

        Map<String, Set<String>> portsByUserGrant = new HashMap<>();
        if (!userGrantIds.isEmpty()) {
            @SuppressWarnings("unchecked")
            List<Object[]> portRows = em.createNativeQuery(
                            "SELECT grant_id, port_id FROM user_resource_grant_ports WHERE grant_id IN ?1")
                    .setParameter(1, userGrantIds)
                    .getResultList();
            for (Object[] r : portRows) {
                portsByUserGrant.computeIfAbsent((String) r[0], k -> new HashSet<>()).add((String) r[1]);
            }
        }

        record EffectiveGrant(boolean allPorts, Set<String> portIds) {}
        Map<String, EffectiveGrant> effective = new LinkedHashMap<>();
        for (Object[] row : grantRows) {
            String grantId    = (String)  row[0];
            String resourceId = (String)  row[1];
            boolean allPorts  = (Boolean) row[2];
            EffectiveGrant existing = effective.get(resourceId);
            if (existing != null && existing.allPorts()) continue;
            if (allPorts) {
                effective.put(resourceId, new EffectiveGrant(true, Set.of()));
            } else {
                Set<String> ids = portsByGrant.getOrDefault(grantId, Set.of());
                if (existing == null) {
                    effective.put(resourceId, new EffectiveGrant(false, new HashSet<>(ids)));
                } else {
                    existing.portIds().addAll(ids);
                }
            }
        }
        // Direct user grants merge the same way concrete role grants do —
        // union of port sets, all-ports wins — just from a different table.
        for (Object[] row : userGrantRows) {
            String grantId    = (String)  row[0];
            String resourceId = (String)  row[1];
            boolean allPorts  = (Boolean) row[2];
            EffectiveGrant existing = effective.get(resourceId);
            if (existing != null && existing.allPorts()) continue;
            if (allPorts) {
                effective.put(resourceId, new EffectiveGrant(true, Set.of()));
            } else {
                Set<String> ids = portsByUserGrant.getOrDefault(grantId, Set.of());
                if (existing == null) {
                    effective.put(resourceId, new EffectiveGrant(false, new HashSet<>(ids)));
                } else {
                    existing.portIds().addAll(ids);
                }
            }
        }

        // Type grants always widen to all-ports — unconditional overwrite is
        // safe here (idempotent whether or not a narrower grant already set
        // this resourceId; all-ports is always the correct, widest result).
        for (String resourceId : typeGrantResourceIds) {
            effective.put(resourceId, new EffectiveGrant(true, Set.of()));
        }

        // Network grants always widen to all-ports too, same reasoning as the
        // type-grant merge above.
        for (String resourceId : networkGrantResourceIds) {
            effective.put(resourceId, new EffectiveGrant(true, Set.of()));
        }

        List<String> resourceIds = new ArrayList<>(effective.keySet());
        @SuppressWarnings("unchecked")
        List<Object[]> resRows = em.createNativeQuery(
                        "SELECT r.id, r.site_id, r.name, r.ip, r.description, r.type, s.name " +
                        "FROM resources r JOIN sites s ON s.id = r.site_id " +
                        "WHERE r.id IN ?1 ORDER BY s.name, r.name")
                .setParameter(1, resourceIds)
                .getResultList();

        @SuppressWarnings("unchecked")
        List<Object[]> portRows = em.createNativeQuery(
                        "SELECT id, resource_id, port, port_end, transport, protocol, label, path_prefix, " +
                        "rdp_clipboard, rdp_file_transfer, rdp_access_mode, " +
                        "max_concurrent_users, max_reservation_minutes, auto_approve_reservations, link_host, default_user, also_sftp " +
                        "FROM resource_ports WHERE resource_id IN ?1 ORDER BY port")
                .setParameter(1, resourceIds)
                .getResultList();

        // Exclusive-capacity state (issue #72), loaded once for the whole list
        // rather than per port. Ports keep appearing here on the strength of
        // the grant alone — that is the point: the portal must be able to show
        // a reservable port *before* the user holds a slot, which is what the
        // "On demand" badge and request button hang off.
        Instant now = Instant.now();
        Map<String, ResourceReservation> myOpenByPort = new HashMap<>();
        Map<String, List<ResourceDto.ReservationHolder>> holdersByPort = new HashMap<>();
        for (ResourceReservation rr : ResourceReservation.<ResourceReservation>list(
                "resourceId in ?1 and status in ?2", resourceIds,
                List.of(ResourceReservation.PENDING, ResourceReservation.ACTIVE))) {
            if (rr.userId.equals(userId)) myOpenByPort.put(rr.portId, rr);
            if (rr.isLiveAt(now)) {
                de.chriscohnen.islandr.user.User holder =
                        de.chriscohnen.islandr.user.User.findById(rr.userId);
                holdersByPort.computeIfAbsent(rr.portId, k -> new ArrayList<>())
                        .add(new ResourceDto.ReservationHolder(rr.userId,
                                holder == null ? rr.userId : holder.name,
                                holder == null ? null : holder.email,
                                rr.endsAt));
            }
        }

        // resource-links-by-name: names come from the resolver's own
        // derivation (DnsQueryHandler.resourceNames), never rebuilt here.
        de.chriscohnen.islandr.settings.Settings st = settingsSvc.get();
        boolean namesOn = st.dnsResolverEnabled;
        boolean namesDefault = namesOn && st.portalLinksUseDnsName;
        Map<String, List<String>> namesByResource = new HashMap<>();
        Map<String, String> fqdnByResource = new HashMap<>();

        Map<String, List<ResourcePortLink>> linksByPort = new HashMap<>();
        if (!portRows.isEmpty()) {
            List<String> allPortIds = portRows.stream().map(r -> (String) r[0]).toList();
            for (ResourcePortLink l : ResourcePortLink.<ResourcePortLink>list("portId in ?1 order by position, id", allPortIds)) {
                linksByPort.computeIfAbsent(l.portId, k -> new ArrayList<>()).add(l);
            }
        }

        Map<String, List<ResourceDto.MyAccessPort>> portsByResource = new HashMap<>();
        for (Object[] p : portRows) {
            String rid = (String) p[1];
            String portId = (String) p[0];
            Integer portEnd = p[3] == null ? null : ((Number) p[3]).intValue();
            boolean rdpClipboard = p[8] == null || ((Number) p[8]).intValue() != 0;
            boolean rdpFileTransfer = p[9] != null && ((Number) p[9]).intValue() != 0;
            String rdpAccessMode = p[10] != null ? (String) p[10] : "native";
            Integer maxUsers = p[11] == null ? null : ((Number) p[11]).intValue();
            Integer maxMinutes = p[12] == null ? null : ((Number) p[12]).intValue();
            boolean autoApprove = p[13] == null || ((Number) p[13]).intValue() != 0;
            String linkChoice = p[14] == null ? null : (String) p[14];
            String linkHost = portalLinkHost(rid, linkChoice, st, namesOn, namesDefault,
                    fqdnByResource, namesByResource);
            // port-multi-links: each further link resolves its host the way the port does; an empty
            // host means the port's own.
            List<ResourceDto.MyAccessLink> extra = linksByPort.getOrDefault(portId, List.of()).stream()
                    .map(l -> new ResourceDto.MyAccessLink(l.label,
                            l.host == null ? linkHost
                                    : portalLinkHost(rid, l.host, st, namesOn, namesDefault, fqdnByResource, namesByResource),
                            l.path))
                    .toList();
            ResourceReservation mine = myOpenByPort.get(portId);
            portsByResource.computeIfAbsent(rid, k -> new ArrayList<>()).add(
                    new ResourceDto.MyAccessPort(
                            portId,
                            ((Number) p[2]).intValue(),
                            portEnd,
                            (String) p[4],
                            (String) p[5],
                            (String) p[6],
                            (String) p[7],
                            rdpClipboard,
                            rdpFileTransfer,
                            rdpAccessMode,
                            maxUsers, maxMinutes, autoApprove,
                            mine == null ? null : mine.id,
                            mine == null ? null : mine.status,
                            mine == null ? null : mine.endsAt,
                            holdersByPort.getOrDefault(portId, List.of()),
                            linkHost,
                            p[15] == null ? null : (String) p[15],
                            extra,
                            p[16] != null && ((Number) p[16]).intValue() != 0));
        }

        List<ResourceDto.MyAccessResource> out = new ArrayList<>(resRows.size());
        for (Object[] r : resRows) {
            String rid = (String) r[0];
            EffectiveGrant grant = effective.get(rid);
            List<ResourceDto.MyAccessPort> allPorts = portsByResource.getOrDefault(rid, List.of());
            List<ResourceDto.MyAccessPort> granted = grant.allPorts()
                    ? allPorts
                    : allPorts.stream().filter(p -> grant.portIds().contains(p.id())).toList();
            out.add(new ResourceDto.MyAccessResource(
                    rid,
                    (String) r[1],
                    (String) r[6],
                    (String) r[2],
                    (String) r[3],
                    (String) r[4],
                    (String) r[5],
                    granted));
        }
        return out;
    }

    /**
     * Global graph for the admin Atlas view (reframed 2026-08-11 from a
     * per-user view to this global one — see the Atlas user-grants design
     * spec): every User, every Resource across every Site, and one edge per
     * contributing grant. Role/type-grants fan out to every user holding
     * that role; direct user-grants (ADR-0024) are already user-scoped, no
     * fan-out needed.
     */
    public AtlasDto.Graph buildAtlasGraph() {
        List<de.chriscohnen.islandr.user.User> users =
                de.chriscohnen.islandr.user.User.<de.chriscohnen.islandr.user.User>listAll(Sort.by("name"));
        List<AtlasDto.UserNode> userNodes = users.stream()
                .map(u -> new AtlasDto.UserNode(u.id, u.name, u.email))
                .toList();

        // Every user's effective role set: explicit user_roles membership
        // plus every auto_all role (Everyone, ADR-0013) — same rule
        // resolveRoleIds applies per-user, computed here for all users at
        // once so role-grants/type-grants can fan out without N+1 queries,
        // and so the frontend's role filter can show true membership
        // (not just "has a grant via this role", which misses roles that
        // hold no resource grant yet).
        @SuppressWarnings("unchecked")
        List<Object[]> membershipRows = em.createNativeQuery(
                        "SELECT user_id, role_id FROM user_roles").getResultList();
        Map<String, Set<String>> roleIdsByUser = new HashMap<>();
        for (Object[] row : membershipRows) {
            roleIdsByUser.computeIfAbsent((String) row[0], k -> new HashSet<>()).add((String) row[1]);
        }
        List<String> autoAllRoleIds = Role.<Role>list("autoAll", true).stream().map(r -> r.id).toList();
        for (de.chriscohnen.islandr.user.User u : users) {
            roleIdsByUser.computeIfAbsent(u.id, k -> new HashSet<>()).addAll(autoAllRoleIds);
        }
        Map<String, List<String>> usersByRole = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : roleIdsByUser.entrySet()) {
            for (String roleId : e.getValue()) {
                usersByRole.computeIfAbsent(roleId, k -> new ArrayList<>()).add(e.getKey());
            }
        }

        List<AtlasDto.RoleOption> roleOptions = Role.<Role>listAll(Sort.by("name")).stream()
                .map(r -> new AtlasDto.RoleOption(r.id, r.name, usersByRole.getOrDefault(r.id, List.of())))
                .toList();

        // Peer name is joined in (not just the id) so the Atlas frontend can label the
        // gateway diamond and drive the "ping the site peer itself" diagnostics action
        // (ADR-0025) without a second round-trip per site.
        @SuppressWarnings("unchecked")
        List<Object[]> siteRows = em.createNativeQuery(
                        "SELECT s.id, s.name, s.cidr, s.gateway_peer_id, p.name, s.edge_hub_id, s.kind "
                                + "FROM sites s LEFT JOIN peers p ON p.id = s.gateway_peer_id "
                                + "ORDER BY s.name")
                .getResultList();
        // atlas-edge-hubs: with edge hubs off, every network is the central hub's.
        boolean edgeHubsOn = settingsSvc.get().edgeHubsEnabled;
        // further address ranges of external networks (site-multi-cidr), grouped by site in order
        java.util.Map<String, List<String>> extraCidrs = new java.util.HashMap<>();
        for (SiteExtraCidr x : SiteExtraCidr.<SiteExtraCidr>list("order by siteId, position")) {
            extraCidrs.computeIfAbsent(x.siteId, k -> new java.util.ArrayList<>()).add(x.cidr);
        }
        List<AtlasDto.SiteNode> siteNodes = siteRows.stream()
                .map(s -> {
                    List<String> all = new java.util.ArrayList<>();
                    all.add((String) s[2]);
                    all.addAll(extraCidrs.getOrDefault((String) s[0], List.of()));
                    return new AtlasDto.SiteNode((String) s[0], (String) s[1], (String) s[2], (String) s[3], (String) s[4],
                            edgeHubsOn ? (String) s[5] : null, (String) s[6], all);
                })
                .toList();
        // Every edge hub, also one that serves no network yet — leaving it out
        // would read as "this hub does not exist".
        List<AtlasDto.EdgeHubNode> edgeHubNodes = !edgeHubsOn ? List.of()
                : EdgeHub.<EdgeHub>list("order by name").stream()
                        .map(h -> new AtlasDto.EdgeHubNode(h.id, h.name)).toList();

        @SuppressWarnings("unchecked")
        List<Object[]> allResRows = em.createNativeQuery(
                        "SELECT r.id, r.site_id, s.name, r.name, r.type, s.cidr, r.ip, r.description, "
                                + "s.gateway_peer_id, gw.name "
                                + "FROM resources r JOIN sites s ON s.id = r.site_id "
                                + "LEFT JOIN peers gw ON gw.id = s.gateway_peer_id "
                                + "ORDER BY s.name, r.name")
                .getResultList();
        List<AtlasDto.ResourceNode> resourceNodes = allResRows.stream()
                .map(r -> new AtlasDto.ResourceNode(
                        (String) r[0], (String) r[3], (String) r[4], (String) r[1], (String) r[2],
                        (String) r[5], (String) r[6], (String) r[7], (String) r[8], (String) r[9]))
                .toList();

        // Only resources are a hard requirement for any edge to exist — site-direct
        // grants don't need a single User row, so an empty userNodes list alone
        // must not suppress them (the role/type/user-direct blocks below degrade
        // to zero edges gracefully on their own when there are no users).
        String[] hubIps = hubIps();

        boolean anyNetworkGrants = RoleNetworkGrant.count() > 0;
        if (resourceNodes.isEmpty() && !anyNetworkGrants) {
            return new AtlasDto.Graph(userNodes, resourceNodes, List.of(), roleOptions, siteNodes,
                    hubIps[0], hubIps[1], edgeHubNodes);
        }

        List<AtlasDto.Edge> edges = new ArrayList<>();

        // Role grants, fanned out to every user holding that role.
        @SuppressWarnings("unchecked")
        List<Object[]> grantRows = em.createNativeQuery(
                        "SELECT g.id, g.role_id, rl.name, g.resource_id, g.all_ports "
                                + "FROM role_resource_grants g JOIN roles rl ON rl.id = g.role_id")
                .getResultList();
        Set<String> limitedGrantIds = new HashSet<>();
        for (Object[] row : grantRows) if (!(Boolean) row[4]) limitedGrantIds.add((String) row[0]);
        Map<String, List<AtlasDto.PortDetail>> portDetailsByGrant = loadPortDetails("role_resource_grant_ports", limitedGrantIds);
        for (Object[] g : grantRows) {
            String grantId = (String) g[0], roleId = (String) g[1], roleName = (String) g[2],
                   resourceId = (String) g[3];
            boolean allPorts = (Boolean) g[4];
            List<AtlasDto.PortDetail> details = allPorts ? List.of() : portDetailsByGrant.getOrDefault(grantId, List.of());
            List<String> portLabels = details.stream()
                    .map(d -> formatPortLabel(d.port(), d.portEnd(), d.protocol())).toList();
            for (String userId : usersByRole.getOrDefault(roleId, List.of())) {
                edges.add(new AtlasDto.Edge("user", userId, resourceId, null, "role", roleId, roleName, allPorts, portLabels, details));
            }
        }

        // Type grants, same fan-out, always all-ports.
        @SuppressWarnings("unchecked")
        List<Object[]> typeGrantRows = em.createNativeQuery(
                        "SELECT g.role_id, rl.name, r.id FROM role_resource_type_grants g "
                                + "JOIN roles rl ON rl.id = g.role_id "
                                + "JOIN resources r ON r.site_id = g.site_id AND r.type = g.resource_type")
                .getResultList();
        for (Object[] g : typeGrantRows) {
            String roleId = (String) g[0], roleName = (String) g[1], resourceId = (String) g[2];
            for (String userId : usersByRole.getOrDefault(roleId, List.of())) {
                edges.add(new AtlasDto.Edge("user", userId, resourceId, null, "type-grant", roleId, roleName, true, List.of(), List.of()));
            }
        }

        // Direct user grants (ADR-0024) — already user-scoped, no fan-out.
        @SuppressWarnings("unchecked")
        List<Object[]> userGrantRows = em.createNativeQuery(
                        "SELECT id, user_id, resource_id, all_ports FROM user_resource_grants")
                .getResultList();
        Set<String> limitedUserGrantIds = new HashSet<>();
        for (Object[] row : userGrantRows) if (!(Boolean) row[3]) limitedUserGrantIds.add((String) row[0]);
        Map<String, List<AtlasDto.PortDetail>> portDetailsByUserGrant = loadPortDetails("user_resource_grant_ports", limitedUserGrantIds);
        for (Object[] g : userGrantRows) {
            String grantId = (String) g[0], userId = (String) g[1], resourceId = (String) g[2];
            boolean allPorts = (Boolean) g[3];
            List<AtlasDto.PortDetail> details = allPorts ? List.of() : portDetailsByUserGrant.getOrDefault(grantId, List.of());
            List<String> portLabels = details.stream()
                    .map(d -> formatPortLabel(d.port(), d.portEnd(), d.protocol())).toList();
            edges.add(new AtlasDto.Edge("user", userId, resourceId, null, "user-direct", null, null, allPorts, portLabels, details));
        }

        // Direct site grants — already site-scoped, no fan-out, symmetric to
        // the user-direct block above but keyed by siteId instead of userId.
        @SuppressWarnings("unchecked")
        List<Object[]> siteGrantRows = em.createNativeQuery(
                        "SELECT id, site_id, resource_id, all_ports FROM site_resource_grants")
                .getResultList();
        Set<String> limitedSiteGrantIds = new HashSet<>();
        for (Object[] row : siteGrantRows) if (!(Boolean) row[3]) limitedSiteGrantIds.add((String) row[0]);
        Map<String, List<AtlasDto.PortDetail>> portDetailsBySiteGrant = loadPortDetails("site_resource_grant_ports", limitedSiteGrantIds);
        for (Object[] g : siteGrantRows) {
            String grantId = (String) g[0], siteId = (String) g[1], resourceId = (String) g[2];
            boolean allPorts = (Boolean) g[3];
            List<AtlasDto.PortDetail> details = allPorts ? List.of() : portDetailsBySiteGrant.getOrDefault(grantId, List.of());
            List<String> portLabels = details.stream()
                    .map(d -> formatPortLabel(d.port(), d.portEnd(), d.protocol())).toList();
            edges.add(new AtlasDto.Edge("site", siteId, resourceId, null, "site-direct", null, null, allPorts, portLabels, details));
        }

        // Network grants (#78, ADR-0029), same fan-out-to-every-role-member
        // pattern as the role/type-grant blocks above — but resourceId is
        // null (there is no single resource) and siteId carries the target.
        @SuppressWarnings("unchecked")
        List<Object[]> networkGrantRows = em.createNativeQuery(
                        "SELECT g.role_id, rl.name, g.site_id FROM role_network_grants g "
                                + "JOIN roles rl ON rl.id = g.role_id")
                .getResultList();
        for (Object[] g : networkGrantRows) {
            String roleId = (String) g[0], roleName = (String) g[1], siteId = (String) g[2];
            for (String userId : usersByRole.getOrDefault(roleId, List.of())) {
                edges.add(new AtlasDto.Edge("user", userId, null, siteId, "network-grant", roleId, roleName, true, List.of(), List.of()));
            }
        }

        return new AtlasDto.Graph(userNodes, resourceNodes, edges, roleOptions, siteNodes,
                hubIps[0], hubIps[1], edgeHubNodes);
    }

    /**
     * The Hub's own tunnel address(es) — network+1 of wgSubnet/wgSubnet6, the same
     * "server address" convention {@link de.chriscohnen.islandr.settings.Settings#effectiveClientDns()}
     * already relies on. Returns {@code [ip4, ip6]}; either slot is null if the
     * corresponding subnet is unset or fails to parse (IPv6 is optional; an
     * unparseable wgSubnet shouldn't be possible — it's {@code @ValidCidr}-enforced
     * on save — but the Atlas graph must never fail to load over it).
     */
    private String[] hubIps() {
        de.chriscohnen.islandr.settings.Settings s =
                de.chriscohnen.islandr.settings.Settings.findById(de.chriscohnen.islandr.settings.Settings.SINGLETON_ID);
        String ip4 = null, ip6 = null;
        try {
            ip4 = de.chriscohnen.islandr.peer.IpSubnet.parse(s.wgSubnet).networkAddress();
        } catch (RuntimeException ignored) { /* graph must load regardless */ }
        if (s.wgSubnet6 != null && !s.wgSubnet6.isBlank()) {
            try {
                ip6 = de.chriscohnen.islandr.peer.IpSubnet.parse(s.wgSubnet6).networkAddress();
            } catch (RuntimeException ignored) { /* IPv6 is optional anyway */ }
        }
        return new String[] { ip4, ip6 };
    }

    /**
     * The ports a set of limited grants is scoped to, keyed by grant id.
     *
     * <p>Three grant kinds — role, user-direct, site-direct — carry ports
     * through three join tables that differ in nothing but their name. They
     * used to carry three copies of this query too, which is the shape a
     * defect takes when only two of them are updated (#83). The table name is
     * the only variable, and it never comes from a request: the three literals
     * below are the only callers.
     *
     * @param joinTable one of {@code role_resource_grant_ports},
     *                  {@code user_resource_grant_ports},
     *                  {@code site_resource_grant_ports}
     */
    private Map<String, List<AtlasDto.PortDetail>> loadPortDetails(String joinTable, Set<String> grantIds) {
        if (grantIds.isEmpty()) return Map.of();
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(
                        "SELECT gp.grant_id, p.id, p.port, p.port_end, p.transport, p.protocol, p.label "
                                + "FROM " + joinTable + " gp "
                                + "JOIN resource_ports p ON p.id = gp.port_id "
                                + "WHERE gp.grant_id IN ?1")
                .setParameter(1, grantIds)
                .getResultList();
        Map<String, List<AtlasDto.PortDetail>> byGrant = new HashMap<>();
        for (Object[] r : rows) {
            Integer portEnd = r[3] == null ? null : ((Number) r[3]).intValue();
            int port = ((Number) r[2]).intValue();
            String protocol = (String) r[5];
            byGrant.computeIfAbsent((String) r[0], k -> new ArrayList<>())
                    .add(new AtlasDto.PortDetail((String) r[1], port, portEnd,
                            (String) r[4], protocol, (String) r[6]));
        }
        return byGrant;
    }

    static String formatPortLabel(int port, Integer portEnd, String protocol) {
        String range = portEnd == null ? String.valueOf(port) : port + "-" + portEnd;
        return (protocol == null || protocol.isBlank()) ? range : protocol + " " + range;
    }

    /**
     * resource-links-by-name: the host a portal link points at, or null for the IP. A partner's
     * public name (external networks) does not depend on the resolver; a DNS label that is gone
     * falls back to the resource's main name.
     */
    private String portalLinkHost(String rid, String linkChoice, de.chriscohnen.islandr.settings.Settings st,
                                  boolean namesOn, boolean namesDefault,
                                  Map<String, String> fqdnByResource, Map<String, List<String>> namesByResource) {
        String fqdn = fqdnByResource.computeIfAbsent(rid, id -> {
            Resource rr = Resource.findById(id);
            return rr == null || rr.linkFqdn == null ? "" : rr.linkFqdn;
        });
        boolean wantsFqdn = !fqdn.isEmpty() && (ResourcePort.LINK_HOST_FQDN.equals(linkChoice)
                || (linkChoice == null && st.portalLinksUseDnsName));
        if (wantsFqdn) return fqdn;
        if (namesOn && !ResourcePort.LINK_HOST_IP.equals(linkChoice) && (linkChoice != null || namesDefault)) {
            List<String> names = namesByResource.computeIfAbsent(rid, dns::resourceNames);
            int dot = linkChoice == null ? -1 : linkChoice.indexOf('.');
            if (dot > 0) {
                // link-host-wildcard: "auth.nas" → "auth." + the resolver's name for "nas"
                String base = linkChoice.substring(dot + 1);
                for (String n : names) {
                    if (n.startsWith(base + ".")) return linkChoice.substring(0, dot) + "." + n;
                }
                return names.isEmpty() ? null : names.get(0);
            }
            return names.stream()
                    .filter(n -> linkChoice != null && n.startsWith(linkChoice + "."))
                    .findFirst()
                    .orElse(names.isEmpty() ? null : names.get(0));
        }
        return null;
    }
}
