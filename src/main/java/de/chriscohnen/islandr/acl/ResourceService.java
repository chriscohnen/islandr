package de.chriscohnen.islandr.acl;

import io.quarkus.panache.common.Sort;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@ApplicationScoped
public class ResourceService {

    public List<Resource> listForSite(String siteId) {
        return Resource.<Resource>list("siteId = ?1", Sort.by("name"), siteId);
    }

    public List<Resource> listAll() {
        return Resource.<Resource>listAll(Sort.by("siteId").and("name"));
    }

    public Resource get(String id) {
        Resource r = Resource.findById(id);
        if (r == null) throw new NotFoundException("resource not found: " + id);
        return r;
    }

    public List<ResourcePort> portsFor(String resourceId) {
        return ResourcePort.<ResourcePort>list(
                "resourceId = ?1", Sort.by("port"), resourceId);
    }

    /**
     * Bulk fetch of every port keyed by its parent resource id — useful for
     * the matrix view, which renders ports inline under each resource header.
     */
    public Map<String, List<ResourcePort>> portsByResource() {
        return ResourcePort.<ResourcePort>listAll(Sort.by("resourceId").and("port"))
                .stream()
                .collect(Collectors.groupingBy(p -> p.resourceId));
    }

    @Transactional
    public Resource create(String siteId, ResourceDto.UpsertRequest req) {
        String ip = req.ip().strip();
        // Existence check on the parent site — catches typos / stale UI state
        // before we get an FK violation buried in a generic 500.
        if (Site.findById(siteId) == null) {
            throw new NotFoundException("site not found: " + siteId);
        }
        if (Resource.count("siteId = ?1 and ip = ?2", siteId, ip) > 0) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("a resource at " + ip + " already exists in this site")
                            .build());
        }
        String dnsName = normalizeDnsName(req.dnsName());
        java.util.Set<String> aliases = normalizeAliases(dnsName, req.dnsAliases());
        checkDnsNameAvailable(siteId, dnsName, req.dnsFlat(), null);
        for (String alias : aliases) checkDnsNameAvailable(siteId, alias, req.dnsFlat(), null);
        Resource r = Resource.createNew(siteId, req.name().strip(), ip, req.description(), req.type());
        r.dnsName = dnsName;
        r.dnsFlat = dnsName != null && req.dnsFlat();
        r.dnsWildcard = dnsName != null && req.dnsWildcard();
        r.dnsAliases = aliases;
        r.ip6 = normalizeIp6(req.ip6());
        r.mac = normalizeMac(req.mac());
        r.linkFqdn = checkedLinkFqdn(siteId, req.linkFqdn());
        r.persist();
        return r;
    }

    @Transactional
    public Resource update(String id, ResourceDto.UpsertRequest req) {
        String ip = req.ip().strip();
        Resource r = get(id);
        // IP can change but must remain unique within the site.
        if (!r.ip.equals(ip)
                && Resource.count("siteId = ?1 and ip = ?2 and id <> ?3", r.siteId, ip, id) > 0) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("a resource at " + ip + " already exists in this site")
                            .build());
        }
        String dnsName = normalizeDnsName(req.dnsName());
        boolean dnsFlat = dnsName != null && req.dnsFlat();
        java.util.Set<String> aliases = normalizeAliases(dnsName, req.dnsAliases());
        checkDnsNameAvailable(r.siteId, dnsName, dnsFlat, id);
        for (String alias : aliases) checkDnsNameAvailable(r.siteId, alias, dnsFlat, id);
        r.name = req.name().strip();
        r.ip = ip;
        r.description = req.description();
        if (req.type() != null && !req.type().isBlank()) {
            r.type = req.type();
        }
        r.dnsName = dnsName;
        r.dnsFlat = dnsFlat;
        r.dnsWildcard = dnsName != null && req.dnsWildcard();
        // update in place: Hibernate tracks the managed collection
        r.ip6 = normalizeIp6(req.ip6());
        r.dnsAliases.clear();
        r.dnsAliases.addAll(aliases);
        r.mac = normalizeMac(req.mac());
        r.linkFqdn = checkedLinkFqdn(r.siteId, req.linkFqdn());
        return r;
    }

    private static final java.util.regex.Pattern FQDN = java.util.regex.Pattern.compile(
            "^(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])?$");

    /** Blank → null. A link name only makes sense for a partner's machine: the
     *  hub never answers it, so on an internal network it would point nowhere.
     *  Lowercased, no trailing dot, a real host name with at least two labels. */
    private static String checkedLinkFqdn(String siteId, String linkFqdn) {
        if (linkFqdn == null || linkFqdn.isBlank()) return null;
        String v = linkFqdn.strip().toLowerCase(java.util.Locale.ROOT);
        if (v.endsWith(".")) v = v.substring(0, v.length() - 1);
        Site site = Site.findById(siteId);
        if (site == null || !Site.KIND_EXTERNAL.equals(site.kind)) {
            throw new WebApplicationException(Response.status(Response.Status.BAD_REQUEST)
                    .entity("linkFqdn is only for resources in an external network").build());
        }
        if (!FQDN.matcher(v).matches()) {
            throw new WebApplicationException(Response.status(Response.Status.BAD_REQUEST)
                    .entity("linkFqdn must be a host name such as icanhazip.com").build());
        }
        return v;
    }


    /** Blank → null (never resolves); otherwise lowercased for a case-insensitive lookup key. */
    private static String normalizeDnsName(String dnsName) {
        return (dnsName == null || dnsName.isBlank()) ? null : dnsName.strip().toLowerCase(java.util.Locale.ROOT);
    }

    /** Blank → null; otherwise trimmed and lowercased (a MAC has no
     *  meaningful case, and OuiVendorLookup already normalizes for lookup —
     *  storing it lowercase just keeps every resource visually consistent).
     *  Package-visibility isn't enough for {@code DiscoveryResource} (a
     *  different package) to reuse this, so it's public — called via FQN
     *  from there, matching this codebase's existing style for the
     *  occasional cross-package static call. */
    public static String normalizeMac(String mac) {
        return (mac == null || mac.isBlank()) ? null : mac.strip().toLowerCase(java.util.Locale.ROOT);
    }

    /** A flat name has no site label to disambiguate it, so its uniqueness
     *  domain is every flat-flagged resource in the whole install; a
     *  non-flat name is only checked within its own site (unchanged from
     *  before ADR-0023's flat option existed) — the two pools never collide
     *  with each other since their resolved FQDN shapes differ. */
    private static void checkDnsNameAvailable(String siteId, String dnsName, boolean dnsFlat, String excludeId) {
        if (dnsName == null) return;
        String other = excludeId == null ? "" : excludeId;
        String scope = dnsFlat ? "dnsFlat = true" : "siteId = ?3 and dnsFlat = false";
        String q = scope + " and id <> ?2 and (lower(dnsName) = ?1 or ?1 member of dnsAliases)";
        long clashes = dnsFlat
                ? Resource.count(q, dnsName, other)
                : Resource.count(q, dnsName, other, siteId);
        if (clashes > 0) {
            String where = dnsFlat ? "already exists" : "already exists in this site";
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("a resource named '" + dnsName + "' " + where)
                            .build());
        }
    }

    /** Blank → null; otherwise it must be an IPv6 literal (the main address
     *  carries IPv4, this one the second family). */
    private static String normalizeIp6(String ip6) {
        if (ip6 == null || ip6.isBlank()) return null;
        String v = ip6.strip();
        if (!v.contains(":")) {
            throw new WebApplicationException(
                    Response.status(Response.Status.BAD_REQUEST).entity("ip6 must be an IPv6 address").build());
        }
        return v;
    }

    /** Lowercased, de-duplicated aliases without the main name; none at all
     *  when there is no main name (an alias without a main name would make
     *  the PTR answer and the admin listing ambiguous). */
    private static java.util.Set<String> normalizeAliases(String dnsName, java.util.List<String> aliases) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (dnsName == null || aliases == null) return out;
        for (String a : aliases) {
            String n = normalizeDnsName(a);
            if (n != null && !n.equals(dnsName)) out.add(n);
        }
        return out;
    }

    @Transactional
    public void delete(String id) {
        Resource r = get(id);
        // ON DELETE CASCADE on resource_ports + grants cleans up the graph.
        r.delete();
    }

    @Transactional
    public ResourcePort addPort(String resourceId, ResourceDto.PortRequest req) {
        Resource r = get(resourceId);  // 404 if missing
        validatePortRange(req.port(), req.portEnd());
        if (portConflictExists(r.id, req.port(), req.portEnd(), req.transport(), null)) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("port " + portSpec(req.port(), req.portEnd()) + "/" + req.transport()
                                    + " already exists on this resource").build());
        }
        ResourcePort p = ResourcePort.createNew(r.id, req.port(), req.portEnd(), req.transport(),
                req.protocol(), req.label(), req.pathPrefix(),
                req.rdpClipboard(), req.rdpFileTransfer(), req.rdpAccessMode());
        applyReservationConfig(p, req);
        p.linkHost = checkedLinkHost(r, req.linkHost());
        p.defaultUser = checkedDefaultUser(req);
        p.alsoSftp = checkedAlsoSftp(req);
        p.persist();
        applyLinks(p, r, req);
        return p;
    }

    @Transactional
    public ResourcePort updatePort(String portId, ResourceDto.PortRequest req) {
        ResourcePort p = ResourcePort.findById(portId);
        if (p == null) throw new NotFoundException("port not found: " + portId);
        validatePortRange(req.port(), req.portEnd());
        boolean changed = p.port != req.port()
                || !java.util.Objects.equals(p.portEnd, req.portEnd())
                || !p.transport.equals(req.transport());
        if (changed && portConflictExists(p.resourceId, req.port(), req.portEnd(), req.transport(), portId)) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("port " + portSpec(req.port(), req.portEnd()) + "/" + req.transport()
                                    + " already exists on this resource").build());
        }
        p.port = req.port();
        p.portEnd = req.portEnd();
        p.transport = req.transport();
        p.protocol = req.protocol();
        p.label = req.label();
        p.pathPrefix = req.pathPrefix();
        p.rdpClipboard = req.rdpClipboard();
        p.rdpFileTransfer = req.rdpFileTransfer();
        p.rdpAccessMode = req.rdpAccessMode() != null ? req.rdpAccessMode() : "native";
        applyReservationConfig(p, req);
        p.linkHost = checkedLinkHost(get(p.resourceId), req.linkHost());
        p.defaultUser = checkedDefaultUser(req);
        p.alsoSftp = checkedAlsoSftp(req);
        applyLinks(p, get(p.resourceId), req);
        return p;
    }

    /**
     * port-multi-links: replaces the port's further links when the request carries a list (null =
     * leave them as they are, so an older client that does not know the field changes nothing).
     * Only a web port keeps links: the scheme comes from the port, and nothing else has one.
     * Each host is checked like the port's own link host.
     */
    private void applyLinks(ResourcePort p, Resource r, ResourceDto.PortRequest req) {
        boolean web = "HTTP".equalsIgnoreCase(p.protocol) || "HTTPS".equalsIgnoreCase(p.protocol);
        if (req.links() == null && web) return;
        ResourcePortLink.delete("portId", p.id);
        if (!web || req.links() == null) return;
        int position = 0;
        for (ResourceDto.PortLinkRequest l : req.links()) {
            String host = l.host() == null || l.host().isBlank() ? null : checkedLinkHost(r, l.host());
            String path = l.path() == null || l.path().isBlank() ? null : l.path().strip();
            ResourcePortLink.createNew(p.id, l.label().strip(), host, path, position++).persist();
        }
    }

    /** port-also-sftp: only an SSH port can offer SFTP too; for any other protocol the flag is dropped. */
    private static boolean checkedAlsoSftp(ResourceDto.PortRequest req) {
        return Boolean.TRUE.equals(req.alsoSftp()) && "SSH".equalsIgnoreCase(req.protocol());
    }

    /** ssh-default-user: only an SSH or SFTP port carries a login name; blank means none. */
    private static String checkedDefaultUser(ResourceDto.PortRequest req) {
        String user = req.defaultUser() == null ? "" : req.defaultUser().strip();
        String protocol = req.protocol() == null ? "" : req.protocol().toLowerCase(java.util.Locale.ROOT);
        boolean takesUser = protocol.equals("ssh") || protocol.equals("sftp");
        return takesUser && !user.isEmpty() ? user : null;
    }

    /**
     * Exclusive-capacity config (issue #72). Turning the limit off (a null
     * maxConcurrentUsers) deliberately leaves any existing reservation rows
     * alone rather than deleting them: they simply stop being consulted, and
     * an admin who flips the limit back on within the hour gets the still-live
     * ones back instead of having silently evicted everyone. The expiry job
     * closes them on schedule either way.
     */
    /** resource-links-by-name: a port may pick "ip" or one of the resource's
     *  own DNS labels — never free text, or the portal would link a name the
     *  resolver does not answer. Blank = follow the global switch. */
    private static String checkedLinkHost(Resource r, String linkHost) {
        if (linkHost == null || linkHost.isBlank()) return null;
        String v = linkHost.strip().toLowerCase(java.util.Locale.ROOT);
        if (v.equals(ResourcePort.LINK_HOST_IP)) return v;
        if (v.equals(ResourcePort.LINK_HOST_FQDN) && r.linkFqdn != null) return v;
        if (v.equals(r.dnsName) || r.dnsAliases.contains(v)) return v;
        if (isWildcardSubdomain(r, v)) return v;
        throw new WebApplicationException(
                Response.status(Response.Status.BAD_REQUEST)
                        .entity("linkHost must be 'ip' or one of the resource's DNS names").build());
    }

    /** link-host-wildcard: "auth.nas" — one DNS label under the resource's main name or an alias,
     *  only while the resolver answers one level below it (dnsWildcard). */
    static boolean isWildcardSubdomain(Resource r, String v) {
        if (!r.dnsWildcard || r.dnsName == null) return false;
        int dot = v.indexOf('.');
        if (dot < 1) return false;
        String sub = v.substring(0, dot), base = v.substring(dot + 1);
        return sub.matches("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")
                && (base.equals(r.dnsName) || r.dnsAliases.contains(base));
    }

    private static void applyReservationConfig(ResourcePort p, ResourceDto.PortRequest req) {
        p.maxConcurrentUsers = req.maxConcurrentUsers();
        p.maxReservationMinutes = req.maxReservationMinutes();
        // Absent (null) means the default, auto-approve — see PortRequest.
        p.autoApproveReservations = req.autoApproveReservations() == null
                || req.autoApproveReservations();
    }

    @Transactional
    public void deletePort(String portId) {
        ResourcePort p = ResourcePort.findById(portId);
        if (p == null) throw new NotFoundException("port not found: " + portId);
        // ON DELETE CASCADE on role_resource_grant_ports — port-specific
        // grants pointing at this port go away with it. Grants with
        // all_ports=true survive (they were never tied to this port row).
        p.delete();
    }

    /**
     * HQL does not support `IS ?param` for nullable columns, so null vs. non-null
     * portEnd requires two separate query shapes.
     * @param excludePortId if non-null, excludes that row (used by updatePort)
     */
    private static boolean portConflictExists(String resourceId, int port, Integer portEnd,
                                              String transport, String excludePortId) {
        if (portEnd == null) {
            if (excludePortId == null) {
                return ResourcePort.count(
                        "resourceId = ?1 and port = ?2 and portEnd is null and transport = ?3",
                        resourceId, port, transport) > 0;
            } else {
                return ResourcePort.count(
                        "resourceId = ?1 and port = ?2 and portEnd is null and transport = ?3 and id <> ?4",
                        resourceId, port, transport, excludePortId) > 0;
            }
        } else {
            if (excludePortId == null) {
                return ResourcePort.count(
                        "resourceId = ?1 and port = ?2 and portEnd = ?3 and transport = ?4",
                        resourceId, port, portEnd, transport) > 0;
            } else {
                return ResourcePort.count(
                        "resourceId = ?1 and port = ?2 and portEnd = ?3 and transport = ?4 and id <> ?5",
                        resourceId, port, portEnd, transport, excludePortId) > 0;
            }
        }
    }

    /** Cross-field validation: port=0 must have portEnd=null; range end must exceed start. */
    private static void validatePortRange(int port, Integer portEnd) {
        if (port == 0 && portEnd != null) {
            throw new BadRequestException("portEnd must be null when port=0 (all-ports sentinel)");
        }
        if (portEnd != null) {
            if (portEnd <= port) {
                throw new BadRequestException("portEnd must be greater than port");
            }
            if (portEnd > 65535) {
                throw new BadRequestException("portEnd must be ≤ 65535");
            }
        }
    }

    private static String portSpec(int port, Integer portEnd) {
        if (port == 0) return "all";
        if (portEnd != null) return port + "-" + portEnd;
        return String.valueOf(port);
    }

    /** Convenience: validate that an admin's "limited" grant actually names ports of THIS resource. */
    static void validatePortsBelongToResource(String resourceId, List<String> portIds) {
        if (portIds == null || portIds.isEmpty()) return;
        long ok = ResourcePort.count("resourceId = ?1 and id in ?2", resourceId, portIds);
        if (ok != portIds.size()) {
            throw new BadRequestException(
                    "one or more port IDs do not belong to resource " + resourceId);
        }
    }
}
