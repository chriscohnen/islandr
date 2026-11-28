package de.chriscohnen.islandr.acl;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.util.List;
import java.util.UUID;

/**
 * port-multi-links: one more link of a web port. The scheme is the port's own (HTTP or HTTPS), so
 * a link is a name and a path. {@code host} follows {@link ResourcePort#linkHost}: null = the
 * port's own host, {@code "ip"}, {@code "@fqdn"} or one of the resource's DNS labels.
 */
@Entity
@Table(name = "resource_port_links")
public class ResourcePortLink extends PanacheEntityBase {

    /** An upper bound, so one port cannot grow a list nobody can read. */
    public static final int MAX_PER_PORT = 20;

    @Id
    @Column(name = "id", nullable = false, length = 36)
    public String id;

    @Column(name = "port_id", nullable = false, length = 36)
    public String portId;

    @Column(name = "label", nullable = false, length = 64)
    public String label;

    @Column(name = "host", length = 255)
    public String host;

    @Column(name = "path", length = 255)
    public String path;

    @Column(name = "position", nullable = false)
    public int position;

    public static ResourcePortLink createNew(String portId, String label, String host, String path, int position) {
        ResourcePortLink l = new ResourcePortLink();
        l.id = UUID.randomUUID().toString();
        l.portId = portId;
        l.label = label;
        l.host = host;
        l.path = path;
        l.position = position;
        return l;
    }

    public static List<ResourcePortLink> forPort(String portId) {
        return list("portId = ?1 order by position, id", portId);
    }
}
