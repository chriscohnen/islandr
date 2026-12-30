package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.peer.PeerSelfShare;
import de.chriscohnen.islandr.user.User;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * BR-053: names the memberships and grants that go with a deleted role, user, network or resource.
 *
 * <p>The foreign keys remove those rows without an entry of their own, so the deletion's entry is
 * the only place that can still tell who lost which access. Call it <em>before</em> the delete.
 *
 * <p>Everything is written out in words, with the names of that moment: once the rows are gone an
 * id leads nowhere. Each list comes with its count, and an empty one is kept, because "nobody was
 * in this role" is an answer too.
 */
@ApplicationScoped
public class DeletionAudit {

    static final String ALL_PORTS = "all (current + future)";

    @PersistenceContext EntityManager em;
    @Inject RoleService roles;

    public Map<String, Object> ofRole(String roleId) {
        List<RoleResourceGrant> onResources = RoleResourceGrant.list("roleId", roleId);
        List<RoleResourceTypeGrant> onTypes = RoleResourceTypeGrant.list("roleId", roleId);
        List<RoleNetworkGrant> onNetworks = RoleNetworkGrant.list("roleId", roleId);
        Map<String, String> ports = rolePorts(onResources);
        Map<String, String> resources = resourceNames(onResources.stream().map(g -> g.resourceId).toList());
        Map<String, String> sites = new HashMap<>(siteNames(onTypes.stream().map(g -> g.siteId).toList()));
        sites.putAll(siteNames(onNetworks.stream().map(g -> g.siteId).toList()));

        List<String> grants = new ArrayList<>();
        for (RoleResourceGrant g : onResources) grants.add(name(resources, g.resourceId) + ": " + ports.get(g.id));
        for (RoleResourceTypeGrant g : onTypes) grants.add(name(sites, g.siteId) + ": " + ofType(g));
        for (RoleNetworkGrant g : onNetworks) grants.add(name(sites, g.siteId) + ": whole network");

        Map<String, Object> out = new LinkedHashMap<>();
        put(out, "member", people(roles.memberUserIds(roleId)).values());
        put(out, "grant", grants);
        return out;
    }

    public Map<String, Object> ofUser(String userId) {
        List<UserResourceGrant> direct = UserResourceGrant.list("userId", userId);
        List<ResourceReservation> open = ResourceReservation.openFor(userId);
        Map<String, String> ports = userPorts(direct);
        Map<String, String> resources = new HashMap<>(resourceNames(direct.stream().map(g -> g.resourceId).toList()));
        resources.putAll(resourceNames(open.stream().map(r -> r.resourceId).toList()));
        Map<String, String> seats = portLabels(open.stream().map(r -> r.portId).toList());

        Map<String, Object> out = new LinkedHashMap<>();
        put(out, "role", roleNames(roles.rolesOfUser(userId)).values());
        put(out, "grant", direct.stream()
                .map(g -> name(resources, g.resourceId) + ": " + ports.get(g.id) + until(g))
                .toList());
        put(out, "reservation", open.stream()
                .map(r -> name(resources, r.resourceId) + ": " + name(seats, r.portId) + ", " + r.status)
                .toList());
        put(out, "share", shares(userId));
        return out;
    }

    public Map<String, Object> ofSite(String siteId) {
        List<RoleResourceTypeGrant> onTypes = RoleResourceTypeGrant.list("siteId", siteId);
        List<RoleNetworkGrant> onNetwork = RoleNetworkGrant.list("siteId", siteId);
        List<SiteResourceGrant> outgoing = SiteResourceGrant.list("siteId", siteId);
        Map<String, String> roleNames = new HashMap<>(roleNames(onTypes.stream().map(g -> g.roleId).toList()));
        roleNames.putAll(roleNames(onNetwork.stream().map(g -> g.roleId).toList()));
        Map<String, String> ports = sitePorts(outgoing);
        Map<String, String> resources = resourceNames(outgoing.stream().map(g -> g.resourceId).toList());

        List<String> grants = new ArrayList<>();
        for (RoleResourceTypeGrant g : onTypes) grants.add("role " + name(roleNames, g.roleId) + ": " + ofType(g));
        for (RoleNetworkGrant g : onNetwork) grants.add("role " + name(roleNames, g.roleId) + ": whole network");
        for (SiteResourceGrant g : outgoing) {
            grants.add("from the network to " + name(resources, g.resourceId) + ": " + ports.get(g.id));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        put(out, "grant", grants);
        return out;
    }

    public Map<String, Object> ofResource(String resourceId) {
        List<RoleResourceGrant> ofRoles = RoleResourceGrant.list("resourceId", resourceId);
        List<UserResourceGrant> ofUsers = UserResourceGrant.list("resourceId", resourceId);
        List<SiteResourceGrant> ofSites = SiteResourceGrant.list("resourceId", resourceId);
        List<ResourceReservation> open = ResourceReservation.list("resourceId = ?1 and status in ?2", resourceId,
                List.of(ResourceReservation.PENDING, ResourceReservation.ACTIVE));
        Map<String, String> roleNames = roleNames(ofRoles.stream().map(g -> g.roleId).toList());
        Map<String, String> siteNames = siteNames(ofSites.stream().map(g -> g.siteId).toList());
        Map<String, String> people = new HashMap<>(people(ofUsers.stream().map(g -> g.userId).toList()));
        people.putAll(people(open.stream().map(r -> r.userId).toList()));
        Map<String, String> ports = new HashMap<>(rolePorts(ofRoles));
        ports.putAll(userPorts(ofUsers));
        ports.putAll(sitePorts(ofSites));
        Map<String, String> seats = portLabels(open.stream().map(r -> r.portId).toList());

        List<String> grants = new ArrayList<>();
        for (RoleResourceGrant g : ofRoles) grants.add("role " + name(roleNames, g.roleId) + ": " + ports.get(g.id));
        for (UserResourceGrant g : ofUsers) {
            grants.add("user " + name(people, g.userId) + ": " + ports.get(g.id) + until(g));
        }
        for (SiteResourceGrant g : ofSites) grants.add("network " + name(siteNames, g.siteId) + ": " + ports.get(g.id));

        Map<String, Object> out = new LinkedHashMap<>();
        put(out, "grant", grants);
        put(out, "reservation", open.stream()
                .map(r -> name(people, r.userId) + ": " + name(seats, r.portId) + ", " + r.status)
                .toList());
        return out;
    }

    // -- wording --------------------------------------------------------------

    private static void put(Map<String, Object> out, String what, Collection<String> names) {
        out.put(what + "Count", names.size());
        out.put(what + "s", names.stream().sorted(String.CASE_INSENSITIVE_ORDER).toList());
    }

    private static String ofType(RoleResourceTypeGrant g) {
        return "all resources of type " + g.resourceType;
    }

    private static String until(UserResourceGrant g) {
        return g.validUntil == null ? "" : ", until " + g.validUntil;
    }

    private static String person(User u) {
        return u.name + " (" + u.email + ")";
    }

    private static String name(Map<String, String> names, String id) {
        return names.getOrDefault(id, id);
    }

    /** Port shares that still stand, in both directions: those a colleague gave this user, and those
     *  on this user's own devices, which end with the device. */
    private static List<String> shares(String userId) {
        List<String> own = Peer.<Peer>list("userId", userId).stream().map(p -> p.id).toList();
        List<PeerSelfShare> live = PeerSelfShare.live(Instant.now()).stream()
                .filter(s -> s.targetUserId.equals(userId) || own.contains(s.ownerPeerId))
                .toList();
        if (live.isEmpty()) return List.of();
        Map<String, String> devices = Peer.<Peer>list("id in ?1", live.stream().map(s -> s.ownerPeerId).toList())
                .stream().collect(Collectors.toMap(p -> p.id, p -> p.name));
        Map<String, String> people = people(live.stream().map(s -> s.targetUserId).toList());
        return live.stream()
                .map(s -> s.port + "/tcp on " + name(devices, s.ownerPeerId) + " for " + name(people, s.targetUserId))
                .toList();
    }

    // -- names by id ------------------------------------------------------------

    private static Map<String, String> people(Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return User.<User>list("id in ?1", ids).stream().collect(Collectors.toMap(u -> u.id, DeletionAudit::person));
    }

    private static Map<String, String> roleNames(Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return Role.<Role>list("id in ?1", ids).stream().collect(Collectors.toMap(r -> r.id, r -> r.name));
    }

    private static Map<String, String> siteNames(Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return Site.<Site>list("id in ?1", ids).stream().collect(Collectors.toMap(s -> s.id, s -> s.name));
    }

    private static Map<String, String> resourceNames(Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return Resource.<Resource>list("id in ?1", ids).stream().collect(Collectors.toMap(r -> r.id, r -> r.name));
    }

    private static Map<String, String> portLabels(Collection<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return ResourcePort.<ResourcePort>list("id in ?1", ids).stream()
                .collect(Collectors.toMap(p -> p.id, ResourcePort::auditLabel));
    }

    // -- ports by grant ---------------------------------------------------------

    private Map<String, String> rolePorts(List<RoleResourceGrant> grants) {
        return ports("role_resource_grant_ports",
                grants.stream().collect(Collectors.toMap(g -> g.id, g -> g.allPorts)));
    }

    private Map<String, String> userPorts(List<UserResourceGrant> grants) {
        return ports("user_resource_grant_ports",
                grants.stream().collect(Collectors.toMap(g -> g.id, g -> g.allPorts)));
    }

    private Map<String, String> sitePorts(List<SiteResourceGrant> grants) {
        return ports("site_resource_grant_ports",
                grants.stream().collect(Collectors.toMap(g -> g.id, g -> g.allPorts)));
    }

    /** @param joinTable one of the three constants above, never input
     *  @param allPorts  grant id to its "every port" flag */
    private Map<String, String> ports(String joinTable, Map<String, Boolean> allPorts) {
        if (allPorts.isEmpty()) return Map.of();
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery(
                        "SELECT grant_id, port_id FROM " + joinTable + " WHERE grant_id IN ?1")
                .setParameter(1, allPorts.keySet())
                .getResultList();
        Map<String, List<String>> portIds = new HashMap<>();
        for (Object[] r : rows) portIds.computeIfAbsent((String) r[0], k -> new ArrayList<>()).add((String) r[1]);
        List<String> wanted = portIds.values().stream().flatMap(Collection::stream).distinct().toList();
        List<ResourcePort> known = wanted.isEmpty() ? List.of() : ResourcePort.list("id in ?1", wanted);

        Map<String, String> out = new HashMap<>();
        allPorts.forEach((grantId, all) -> {
            List<String> ids = portIds.getOrDefault(grantId, List.of());
            out.put(grantId, all ? ALL_PORTS : known.stream()
                    .filter(p -> ids.contains(p.id))
                    .sorted(Comparator.comparingInt((ResourcePort p) -> p.port).thenComparing(p -> p.transport))
                    .map(ResourcePort::auditLabel)
                    .collect(Collectors.joining(", ")));
        });
        return out;
    }
}
