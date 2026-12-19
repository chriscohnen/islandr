package de.chriscohnen.islandr.acl;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import de.chriscohnen.islandr.validation.ValidIpAddress;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * A named host inside a {@link Site}, identified by IP. The (site, ip) pair
 * is unique so an admin can't accidentally register the same target under
 * two names within the same network. Across sites the same IP is allowed
 * (private ranges reused across remote LANs is common).
 */
@Entity
@Table(name = "resources")
public class Resource extends PanacheEntityBase {

    @Id
    @Column(name = "id", nullable = false, length = 36)
    public String id;

    @NotBlank
    @Column(name = "site_id", nullable = false, length = 36)
    public String siteId;

    @NotBlank
    @Column(name = "name", nullable = false)
    public String name;

    @NotBlank
    @ValidIpAddress
    @Column(name = "ip", nullable = false, length = 45)
    public String ip;

    /** Optional second, IPv6 address (dual stack): the resource's DNS names then
     *  answer AAAA with it next to the A record for {@link #ip}. */
    @ValidIpAddress
    @Column(name = "ip6", length = 45)
    public String ip6;

    @Column(name = "description", columnDefinition = "TEXT")
    public String description;

    /** UI-metadata; not enforced against the firewall model. The set of valid
     *  values lives entirely in {@code ResourceDto}/{@code DiscoveryDto}'s
     *  {@code @Pattern} regex now — the column itself carries no CHECK
     *  constraint (removed in V80, {@code db.migration.V80__resource_type_open_set}),
     *  so adding a type is a regex-and-GUI change, not a migration. */
    @NotBlank
    @Column(name = "type", nullable = false, length = 32)
    public String type;

    /** Optional DNS label for the resource-name resolver (ADR-0023, MVP —
     *  admin-typed, no automatic discovery yet). Lowercase DNS label syntax
     *  (letters/digits/hyphens, not starting or ending with a hyphen), matched
     *  against the standalone-label RFC 1035 rule. Null = never resolves. */
    @Pattern(regexp = "^$|^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$",
            message = "must be a lowercase DNS label (letters, digits, hyphens; not starting/ending with a hyphen)")
    @Column(name = "dns_name", length = 63)
    public String dnsName;

    /** Further names of this resource (a reverse proxy picks the app by FQDN).
     *  Same IP, same scope as {@link #dnsName} ({@link #dnsFlat} applies to all),
     *  lowercase labels, unique like the main name. Empty unless {@code dnsName}
     *  is set. */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "resource_dns_aliases", joinColumns = @JoinColumn(name = "resource_id"))
    @Column(name = "name", nullable = false, length = 63)
    public Set<String> dnsAliases = new LinkedHashSet<>();

    /** When true, this resource resolves as {@code <dnsName>.<zone>} directly —
     *  no site subdomain layer — instead of {@code <dnsName>.<site>.<zone>}
     *  (ADR-0023 follow-up). Meaningless unless {@code dnsName} is also set.
     *  Uniqueness for a flat name is checked globally (no site label left to
     *  disambiguate it), unlike the per-site check for non-flat names. */
    @Column(name = "dns_flat", nullable = false, columnDefinition = "INTEGER")
    public boolean dnsFlat = false;

    /** When true, {@code <label>.<name>} resolves to this resource too, for its main name and
     *  every alias — one label deep, like a wildcard certificate. An exact name elsewhere wins.
     *  Meaningless unless {@code dnsName} is set. */
    @Column(name = "dns_wildcard", nullable = false, columnDefinition = "INTEGER")
    public boolean dnsWildcard = false;

    /** The public name of a partner machine in an external network, for portal
     *  links only. A full host name, outside the hub's zone, not unique (a
     *  service behind a CDN has several addresses under one name) and never
     *  answered by the hub's resolver. Null elsewhere. */
    @Column(name = "link_fqdn", length = 253)
    public String linkFqdn;

    /** Discovered via ARP during a scan, or set via the on-demand /identify
     *  action (issue #76). Canonical lowercase "aa:bb:cc:dd:ee:ff" form.
     *  Vendor is never stored — always derived from OuiVendorLookup at read
     *  time, so a later table refresh never leaves a stale name behind. */
    @Column(name = "mac", length = 17)
    public String mac;

    @Column(name = "created_at", nullable = false)
    public Instant createdAt;

    public static Resource createNew(String siteId, String name, String ip, String description, String type) {
        Resource r = new Resource();
        r.id = UUID.randomUUID().toString();
        r.siteId = siteId;
        r.name = name;
        r.ip = ip;
        r.description = description;
        r.type = type == null || type.isBlank() ? "computer" : type;
        r.createdAt = Instant.now();
        return r;
    }
}
