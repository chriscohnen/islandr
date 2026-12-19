package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.validation.ValidIpAddress;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

public final class ResourceDto {

    public record Response(
            String id,
            String siteId,
            String name,
            String ip,
            // Optional second, IPv6 address (dual stack). Null = none.
            String ip6,
            String description,
            String type,
            // Optional DNS label for the resource-name resolver (ADR-0023, MVP).
            // Null = this resource never resolves through it.
            String dnsName,
            // When true, resolves as "<dnsName>.<zone>" directly — no site
            // subdomain (ADR-0023 follow-up). Meaningless unless dnsName is set.
            boolean dnsFlat,
            // Further names, same IP and scope as dnsName. Sorted.
            List<String> dnsAliases,
            List<PortResponse> ports,
            Instant createdAt,
            // Discovered via ARP (import) or the on-demand /identify action
            // (issue #76). Null = never learned.
            String mac,
            // Never persisted — derived from the bundled OUI table at read
            // time so a later table refresh can't leave a stale name behind.
            String vendor,
            // Public name for portal links; external networks only. Null = none.
            String linkFqdn,
            // Also answers one label below dnsName and each alias ("*.<name>").
            boolean dnsWildcard
    ) {
        public static Response from(Resource r, List<PortResponse> ports) {
            return new Response(r.id, r.siteId, r.name, r.ip, r.ip6, r.description, r.type, r.dnsName, r.dnsFlat,
                    r.dnsAliases.stream().sorted().toList(), ports, r.createdAt, r.mac,
                    de.chriscohnen.islandr.discovery.OuiVendorLookup.vendorFor(r.mac).orElse(null), r.linkFqdn, r.dnsWildcard);
        }
    }

    public record PortResponse(
            String id,
            int port,
            Integer portEnd,
            String transport,
            String protocol,
            String label,
            String pathPrefix,
            boolean rdpClipboard,
            boolean rdpFileTransfer,
            String rdpAccessMode,
            // Exclusive-capacity config (issue #72). maxConcurrentUsers null =
            // unlimited, i.e. not reservable — the default for every port that
            // predates #72.
            Integer maxConcurrentUsers,
            Integer maxReservationMinutes,
            boolean autoApproveReservations,
            Instant createdAt,
            String linkHost,
            String defaultUser,
            // port-multi-links: the further links of a web port, in order
            List<PortLinkView> links,
            // port-also-sftp: an SSH port that also offers SFTP
            boolean alsoSftp
    ) {
        public static PortResponse from(ResourcePort p) {
            return new PortResponse(p.id, p.port, p.portEnd, p.transport, p.protocol, p.label,
                    p.pathPrefix, p.rdpClipboard, p.rdpFileTransfer, p.rdpAccessMode,
                    p.maxConcurrentUsers, p.maxReservationMinutes, p.autoApproveReservations,
                    p.createdAt, p.linkHost, p.defaultUser,
                    ResourcePortLink.forPort(p.id).stream()
                            .map(l -> new PortLinkView(l.label, l.host, l.path)).toList(),
                    p.alsoSftp);
        }
    }

    /** One further link of a web port as the admin form edits it: {@code host} empty = the port's own. */
    public record PortLinkView(String label, String host, String path) {}

    public record PortLinkRequest(
            @NotBlank @Size(max = 64) String label,
            @Pattern(regexp = "^(@fqdn|ip|[a-z0-9-]{0,63}|[a-z0-9-]{1,63}\\.[a-z0-9-]{1,63})$", message = "host must be 'ip', '@fqdn' or one of the resource's DNS names")
            String host,
            @Pattern(regexp = "^(/[^\\s]*)?$", message = "path must start with /")
            @Size(max = 255) String path
    ) {}

    /** What "Mein Zugang" gets for one further link: the host is already resolved (null = the IP). */
    public record MyAccessLink(String label, String host, String path) {}

    public record UpsertRequest(
            @NotBlank String name,
            @NotBlank @ValidIpAddress
            String ip,
            String description,
            // Optional in the request; defaults to 'computer' if null/blank.
            // The database no longer constrains this (V80 dropped the CHECK) —
            // this Pattern against ResourceTypes.PATTERN is the only gate left,
            // so the UI must restrict the input to the same set.
            @Pattern(regexp = "^(" + ResourceTypes.PATTERN + ")?$",
                    message = "type must be one of: " + ResourceTypes.LIST_FOR_MESSAGE)
            String type,

            // Optional — DNS label for the resource-name resolver (ADR-0023).
            // Blank/null = never resolves. Lowercased and stripped by ResourceService.
            @Pattern(regexp = "^$|^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$",
                    message = "must be a DNS label (letters, digits, hyphens; not starting/ending with a hyphen)")
            String dnsName,

            // Optional — true resolves this resource directly under the zone
            // apex, no site subdomain (ADR-0023 follow-up). Ignored when dnsName
            // is blank.
            boolean dnsFlat,

            // Optional (issue #76) — discovered via ARP, or typed/accepted from
            // the on-demand /identify action. No format validation beyond a
            // loose length cap; malformed input just won't match anything in
            // the OUI table (ResourceService normalizes/lowercases it).
            @jakarta.validation.constraints.Size(max = 17)
            String mac,

            // Optional — further DNS names for the same resource (same scope
            // as dnsName). Ignored when dnsName is blank.
            @jakarta.validation.constraints.Size(max = 16)
            List<@Pattern(regexp = "^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$",
                    message = "must be a DNS label (letters, digits, hyphens; not starting/ending with a hyphen)")
                    String> dnsAliases,

            // Optional — second, IPv6 address of the same resource (dual stack).
            @ValidIpAddress
            String ip6,

            // Optional — the public host name a partner machine in an external
            // network is known by, for portal links. Checked in ResourceService.
            @jakarta.validation.constraints.Size(max = 253)
            String linkFqdn,

            // Optional — also answer one label below the name and each alias. Ignored
            // when dnsName is blank.
            boolean dnsWildcard
    ) {
        /** Request without the wildcard flag. */
        public UpsertRequest(String name, String ip, String description, String type,
                             String dnsName, boolean dnsFlat, String mac, List<String> dnsAliases,
                             String ip6, String linkFqdn) {
            this(name, ip, description, type, dnsName, dnsFlat, mac, dnsAliases, ip6, linkFqdn, false);
        }

        /** Request without the link name. */
        public UpsertRequest(String name, String ip, String description, String type,
                             String dnsName, boolean dnsFlat, String mac, List<String> dnsAliases, String ip6) {
            this(name, ip, description, type, dnsName, dnsFlat, mac, dnsAliases, ip6, null);
        }

        /** Request without the IPv6 address. */
        public UpsertRequest(String name, String ip, String description, String type,
                             String dnsName, boolean dnsFlat, String mac, List<String> dnsAliases) {
            this(name, ip, description, type, dnsName, dnsFlat, mac, dnsAliases, null, null);
        }

        /** Request without aliases — keeps callers that predate them unchanged. */
        public UpsertRequest(String name, String ip, String description, String type,
                             String dnsName, boolean dnsFlat, String mac) {
            this(name, ip, description, type, dnsName, dnsFlat, mac, null, null, null);
        }
    }

    /** Read-only result of the on-demand /identify action (issue #76) — never
     *  persists anything; the admin applies what they want via the ordinary
     *  save (PUT) afterward. Any field may be null (off-link, mock mode, or
     *  nothing answered). */
    public record IdentifyResponse(String hostname, String mac, String vendor) {}

    /**
     * Resource as seen by the end-user in their self-service portal.
     * Only the ports this user is actually granted are included
     * (either all of them when allPorts=true, or the limited set).
     */
    public record MyAccessResource(
            String id,
            String siteId,
            String siteName,
            String name,
            String ip,
            String description,
            String type,
            List<MyAccessPort> grantedPorts
    ) {}

    /**
     * One granted port as the portal sees it (issue #72): the port itself plus
     * whatever the *calling user* needs to know about its exclusive-capacity
     * state. Deliberately a separate shape from {@link PortResponse}, which
     * the admin views share — "my reservation" has no meaning in a listing
     * that is not scoped to one person.
     *
     * <p>Flat rather than wrapping a PortResponse so the portal template keeps
     * addressing {@code p.port} / {@code p.protocol} directly.
     */
    public record MyAccessPort(
            String id,
            int port,
            Integer portEnd,
            String transport,
            String protocol,
            String label,
            String pathPrefix,
            boolean rdpClipboard,
            boolean rdpFileTransfer,
            String rdpAccessMode,
            // Null maxConcurrentUsers = not reservable; the rest of the
            // reservation fields are then meaningless. That is the default.
            Integer maxConcurrentUsers,
            Integer maxReservationMinutes,
            boolean autoApproveReservations,
            // The caller's own open reservation on this port, if any.
            String myReservationId,
            String myReservationStatus,
            java.time.Instant myReservationEndsAt,
            // Who holds a slot right now, so the portal can say "in use by
            // Jane until 14:30" — and hand over an address to ask.
            List<ReservationHolder> holders,
            // resource-links-by-name: the DNS name the portal builds this
            // port's links from, or null for the IP. Already decided here
            // (switch, port override, resolver on) so the portal just uses it.
            String linkHost,
            // ssh-default-user: the login name for an SSH/SFTP link, or null.
            String defaultUser,
            // port-multi-links: further links of a web port, hosts resolved like linkHost.
            List<MyAccessLink> links,
            // port-also-sftp: an SSH port that also offers an SFTP link
            boolean alsoSftp
    ) {}

    /** One current holder of a capacity-limited port (issue #72). */
    public record ReservationHolder(String userId, String userName, String userEmail,
                                    java.time.Instant until) {}

    /**
     * Portal view for one user: their granted resources plus the portal-level flags
     * they need but cannot read from the admin-only settings endpoint —
     * {@code ironRdpEnabled} gates the "open in browser" RDP button,
     * {@code peerSelfShareEnabled} gates the "share a port" action
     * (peer-self-share) on the caller's own devices.
     */
    public record MyAccessResponse(
            boolean ironRdpEnabled,
            boolean peerSelfShareEnabled,
            List<MyAccessResource> resources
    ) {}

    /** On-demand reachability check (myaccess-reachability-indicator):
     *  {@code reachable} is null when the resource has no granted TCP port to
     *  probe at all — not a guess, an honest "cannot tell". {@code latencyMs}
     *  is only ever set alongside {@code reachable: true}. */
    public record ReachabilityView(Boolean reachable, Integer latencyMs) {}

    public record PortRequest(
            @Min(0) @Max(65535) int port,
            Integer portEnd,
            @NotBlank
            @Pattern(regexp = "^(tcp|udp|both)$", message = "transport must be 'tcp', 'udp', or 'both'")
            String transport,
            @NotBlank String protocol,
            String label,
            @Pattern(regexp = "^(/[^\\s]*)?$", message = "pathPrefix must start with /")
            String pathPrefix,
            // RDP-specific — ignored for non-RDP protocols
            boolean rdpClipboard,
            boolean rdpFileTransfer,
            @Pattern(regexp = "^(native|web-only)$", message = "rdpAccessMode must be 'native' or 'web-only'")
            String rdpAccessMode,

            // Exclusive-capacity config (issue #72). Nullable on purpose: null
            // maxConcurrentUsers means "not capacity-limited", which is both
            // the default and how an admin turns the feature back off.
            @Min(value = 1, message = "maxConcurrentUsers must be at least 1")
            Integer maxConcurrentUsers,
            @Min(value = 5, message = "maxReservationMinutes must be at least 5")
            Integer maxReservationMinutes,
            // Boxed on purpose: a record's primitive boolean deserialises to
            // FALSE when the client omits the key, which would silently mean
            // "every request needs an admin decision" — the opposite of the
            // intended default. Null here is read as true by the service.
            Boolean autoApproveReservations,
            // resource-links-by-name: null/blank = follow the global switch,
            // "ip", or one of the resource's own DNS labels (checked in the service).
            @Pattern(regexp = "^(@fqdn|[a-z0-9-]{0,63}|[a-z0-9-]{1,63}\\.[a-z0-9-]{1,63})$", message = "linkHost must be 'ip', '@fqdn' or one of the resource's DNS names")
            String linkHost,
            // ssh-default-user: a login name only — letters, digits, dot, underscore, hyphen. No
            // space, "@" or "/", so it cannot reshape the ssh:// address it goes into. Used for
            // SSH and SFTP ports; dropped for every other protocol.
            @Pattern(regexp = "^[A-Za-z0-9._-]{0,64}$", message = "defaultUser may only contain letters, digits, '.', '_' and '-'")
            String defaultUser,
            // port-multi-links: further links of an HTTP/HTTPS port. null = leave the port's links as
            // they are; an empty list removes them. Dropped for every other protocol.
            @jakarta.validation.Valid
            @Size(max = 20, message = "at most 20 links per port")
            List<PortLinkRequest> links,
            // port-also-sftp: SSH ports only; null/false = no
            Boolean alsoSftp
    ) {}

    /** Bulk-delete request: the resource ids to remove (missing ids are skipped). */
    public record BulkDeleteRequest(List<String> ids) {}

    public record BulkDeleteResult(int deleted) {}

    private ResourceDto() {}
}
