-- port-multi-links: further links of a web (HTTP/HTTPS) port, for "Mein Zugang". Several
-- applications behind one address and port (a reverse proxy) differ by host name and path.
-- host uses the port's link-host vocabulary: empty = the port's own, "ip", "@fqdn" or a DNS label.
CREATE TABLE resource_port_links (
    id        VARCHAR(36)  NOT NULL PRIMARY KEY,
    port_id   VARCHAR(36)  NOT NULL REFERENCES resource_ports(id) ON DELETE CASCADE,
    label     VARCHAR(64)  NOT NULL,
    host      VARCHAR(255),
    path      VARCHAR(255),
    position  INTEGER      NOT NULL DEFAULT 0
);
CREATE INDEX idx_resource_port_links_port ON resource_port_links(port_id);
