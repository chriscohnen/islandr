package de.chriscohnen.islandr.admin;

import de.chriscohnen.islandr.crypto.EncryptionService;
import de.chriscohnen.islandr.crypto.UnreadableSecretException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.hibernate.Session;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The export's table dump (format version 3): every column of every table,
 * read from the schema itself rather than from a list somebody has to keep in
 * step with it.
 *
 * <p>Format versions 1 and 2 named their fields by hand, and every column added
 * after 1.1.0 was silently lost on restore — an external network came back as an
 * internal one, DNS names and RDP options vanished, and the whole of webhooks
 * and edge hubs was never written at all. Here a new table or column travels
 * the moment a migration creates it; the only decision a developer can still
 * take is to leave something out, and that is the explicit {@link #EXCLUDED_TABLES}
 * and {@link #EXCLUDED_COLUMNS}, with a reason each.
 *
 * <p>Values travel as the database holds them (text, integer, real, blob), over
 * plain JDBC. That keeps a timestamp the exact string it was, which matters: the
 * SQLite driver can only read back one format, and a "helpful" conversion on the
 * way in bricks the row (see {@code ConfigImportRoundTripTest}).
 */
@ApplicationScoped
public class ConfigTables {

    /** Not configuration: state that is rebuilt, expires, or belongs to this host. */
    static final Set<String> EXCLUDED_TABLES = Set.of(
            "flyway_schema_history",
            "sessions",                 // a restore signs nobody in
            "audit_log",                // history of this hub, not its configuration
            "peer_daily_activity",      // history
            "resource_reservations",    // transient session state: nobody holds anything after a rebuild
            "firewall_state",           // what this host last applied
            "pending_peer_removals",    // keys this host still owes a removal for
            "backup_config");           // the bucket the admin just typed in to restore

    /** Runtime readings of this host's WireGuard interface, stale the moment they are restored. */
    static final Map<String, Set<String>> EXCLUDED_COLUMNS = Map.of(
            "peers", Set.of("last_seen_at", "last_seen_endpoint", "connected_since",
                    "last_sampled_rx_bytes", "last_sampled_tx_bytes"));

    /**
     * The settings row exists on every install and is updated, never replaced.
     * These columns belong to the host the backup is restored onto: its WireGuard
     * identity and public address, its uplink, its certificate and the proxy in
     * front of it. A fresh install keeps its own.
     */
    static final Set<String> HOST_BOUND_SETTINGS = Set.of(
            "id", "updated_at", "updated_by",
            "wg_server_public_key", "wg_server_endpoint", "wan_interface",
            "tls_mode", "tls_cert_pem", "tls_key_pem", "tls_cert_path", "tls_key_path",
            "trusted_proxies", "client_ip_header");

    /**
     * The hub's certificate for Microsoft Entra ID and the method that selects it. A private-key-free
     * export leaves them all out together: a certificate without its key signs nothing, and a restored
     * hub that believed it had one would fall back to nothing at all.
     */
    static final Set<String> ENTRA_CERTIFICATE_COLUMNS = Set.of(
            "auth_method", "cert_pem", "cert_key_pem", "cert_not_after",
            "next_cert_pem", "next_cert_key_pem", "next_cert_not_after");

    /**
     * Credentials that stay out of a dump made without secrets, whatever their table. The nullable
     * ones are left out column by column; a restore reads their absence as "none set".
     */
    static final Map<String, Set<String>> SECRET_COLUMNS = Map.of(
            "peers", Set.of("private_key_pem"),
            "users", Set.of("password_hash"),
            "oidc_providers", Set.of("client_secret"),
            "oidc_custom_providers", Set.of("client_secret"));

    /**
     * Tables that are nothing but credentials, or whose rows cannot exist without one (a webhook
     * without its signing secret, an API key without its hash). A dump without secrets leaves them
     * out whole; a restore leaves a table the file does not mention as it is.
     */
    static final Set<String> SECRET_TABLES = Set.of("api_keys", "api_key_scopes", "webhooks", "webauthn_credentials");

    private static final String SETTINGS = "settings";
    private static final String DEVICE_KEY = "peers.private_key_pem";
    private static final String BLOB_KEY = "b64";

    /** Marks a value that is encrypted in the database and readable in the backup file (BR-055). */
    private static final String SECRET_KEY = "secret";

    @Inject EntityManager em;
    @Inject EncryptionService encryption;

    /** Every table the export carries, in a stable order. */
    List<String> tables(Connection c) throws SQLException {
        return tables(c, true);
    }

    private List<String> tables(Connection c, boolean includeSecrets) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name")) {
            while (rs.next()) {
                String name = rs.getString(1);
                if (!EXCLUDED_TABLES.contains(name) && (includeSecrets || !SECRET_TABLES.contains(name))) out.add(name);
            }
        }
        return out;
    }

    /**
     * Pre-shared keys have a switch of their own. The hub and the device must hold the same one, so a
     * restore without them leaves every device with a configuration the hub no longer answers; unlike
     * a private key, a pre-shared key is something a backup is expected to carry.
     */
    private boolean excludedColumn(String table, String column, boolean includePrivateKeys, boolean includePresharedKeys) {
        if ("peers".equals(table) && "preshared_key".equals(column) && !includePresharedKeys) return true;
        return excludedColumn(table, column, includePrivateKeys);
    }

    private boolean excludedColumn(String table, String column, boolean includePrivateKeys) {
        if (SETTINGS.equals(table) && (HOST_BOUND_SETTINGS.contains(column) || column.startsWith("acme_")
                || column.startsWith("pending_"))) {
            return true;
        }
        if (!includePrivateKeys && SECRET_COLUMNS.getOrDefault(table, Set.of()).contains(column)) return true;
        if ("oidc_providers".equals(table) && ENTRA_CERTIFICATE_COLUMNS.contains(column) && !includePrivateKeys) return true;
        return EXCLUDED_COLUMNS.getOrDefault(table, Set.of()).contains(column);
    }

    public Map<String, List<Map<String, Object>>> dump(boolean includePrivateKeys) {
        return dump(includePrivateKeys, includePrivateKeys);
    }

    @Transactional
    public Map<String, List<Map<String, Object>>> dump(boolean includePrivateKeys, boolean includePresharedKeys) {
        return dump(includePrivateKeys, includePresharedKeys, false);
    }

    /**
     * Everything, with the values this hub keeps encrypted written readable, so that a hub with
     * another {@code ISLANDR_ENCRYPTION_KEY} can store them under its own (BR-055, ADR-0038).
     * <b>Only for a file that is encrypted as a whole.</b>
     */
    @Transactional
    public Map<String, List<Map<String, Object>>> dumpForEncryptedFile() {
        return dump(true, true, true);
    }

    private Map<String, List<Map<String, Object>>> dump(boolean includePrivateKeys, boolean includePresharedKeys, boolean readable) {
        em.flush();
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        em.unwrap(Session.class).doWork(c -> {
            for (String table : tables(c, includePrivateKeys)) {
                List<Map<String, Object>> rows = new ArrayList<>();
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT * FROM \"" + table + "\"")) {
                    ResultSetMetaData md = rs.getMetaData();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= md.getColumnCount(); i++) {
                            String col = md.getColumnName(i);
                            if (excludedColumn(table, col, includePrivateKeys, includePresharedKeys)) continue;
                            Object v = rs.getObject(i);
                            if (v instanceof byte[] bytes) {
                                v = Map.of(BLOB_KEY, Base64.getEncoder().encodeToString(bytes));
                            } else if (readable && v instanceof String s && encryption.isEncrypted(s)) {
                                v = readable(s);
                            }
                            row.put(col, v);
                        }
                        rows.add(row);
                    }
                }
                out.put(table, rows);
            }
        });
        return out;
    }

    /** A value this hub cannot read itself travels as it is: the backup must not fail over it. */
    private Object readable(String stored) {
        try {
            return Map.of(SECRET_KEY, encryption.decrypt(stored));
        } catch (UnreadableSecretException e) {
            return stored;
        }
    }

    /**
     * Replaces the content of every table the file carries; a table the file does
     * not mention is left as it is. Foreign keys are checked once, at commit, so
     * the order rows go in and out does not matter and the sites-and-peers cycle
     * needs no special care. A violation at commit fails the whole import, which
     * rolls back — the existing configuration survives a bad file.
     *
     * @return the values this hub cannot use, counted by {@code table.column} (BR-055); empty when all is well
     */
    @Transactional
    public Map<String, Integer> restore(Map<String, List<Map<String, Object>>> tables) {
        Map<String, Integer> unreadable = new TreeMap<>();
        em.flush();
        em.unwrap(Session.class).doWork(c -> {
            try (Statement st = c.createStatement()) {
                st.execute("PRAGMA defer_foreign_keys = ON");
            }
            List<String> present = new ArrayList<>();
            for (String table : tables(c)) {
                if (tables.get(table) != null) present.add(table);
            }
            // All deletes before any insert: a parent's delete cascades into its
            // children, and a child restored earlier would be swept away with it.
            for (String table : present) {
                if (SETTINGS.equals(table)) continue;
                try (Statement st = c.createStatement()) {
                    st.executeUpdate("DELETE FROM \"" + table + "\"");
                }
            }
            for (String table : present) {
                Set<String> known = columns(c, table);
                if (SETTINGS.equals(table)) {
                    restoreSettings(c, tables.get(table), known, unreadable);
                    continue;
                }
                for (Map<String, Object> row : tables.get(table)) insert(c, table, row, known, unreadable);
            }
            requireFirewallSafe(c, present);
        });
        em.clear();
        return unreadable;
    }

    /** Columns whose value is written into the firewall ruleset as it stands, and what each must be. */
    private enum Shape { IP, CIDR, CIDR_LIST, TRANSPORT }

    private record Checked(String table, String column, Shape shape) {}

    private static final List<Checked> FIREWALL_TEXT = List.of(
            new Checked("resources", "ip", Shape.IP),
            new Checked("resources", "ip6", Shape.IP),
            new Checked("peers", "assigned_ip", Shape.IP),
            new Checked("peers", "assigned_ip6", Shape.IP),
            new Checked("peers", "site_allowed_cidrs", Shape.CIDR_LIST),
            new Checked("sites", "cidr", Shape.CIDR),
            new Checked("site_extra_cidrs", "cidr", Shape.CIDR),
            new Checked("resource_ports", "transport", Shape.TRANSPORT));

    /**
     * An import writes tables as they are, past the validators the API runs, and the rule builder
     * puts addresses and protocol words into nftables text that is applied as root. A file that
     * carries anything but an IP literal, a CIDR or tcp/udp/both there is refused whole: the
     * exception rolls the import back, and the message names the place, never the value.
     */
    private static void requireFirewallSafe(Connection c, List<String> present) throws SQLException {
        for (Checked check : FIREWALL_TEXT) {
            if (!present.contains(check.table())) continue;
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT \"" + check.column() + "\" FROM \"" + check.table() + "\"")) {
                while (rs.next()) {
                    String v = rs.getString(1);
                    if (v == null || v.isEmpty() && check.shape() != Shape.TRANSPORT) continue;
                    if (!valid(check.shape(), v)) {
                        throw new jakarta.ws.rs.BadRequestException("the file has a value in " + check.table() + "."
                                + check.column() + " that is not allowed there (expected "
                                + switch (check.shape()) {
                                    case IP -> "an IP address";
                                    case CIDR -> "a CIDR such as 10.0.0.0/24";
                                    case CIDR_LIST -> "a comma-separated list of CIDRs";
                                    case TRANSPORT -> "tcp, udp or both";
                                } + "); nothing was imported");
                    }
                }
            }
        }
    }

    private static boolean valid(Shape shape, String v) {
        return switch (shape) {
            case IP -> de.chriscohnen.islandr.validation.IpLiteral.isIp(v);
            case CIDR -> de.chriscohnen.islandr.validation.IpLiteral.isCidr(v);
            case CIDR_LIST -> java.util.Arrays.stream(v.split(",")).map(String::trim)
                    .allMatch(de.chriscohnen.islandr.validation.IpLiteral::isCidr);
            case TRANSPORT -> v.equals("tcp") || v.equals("udp") || v.equals("both");
        };
    }

    private static Set<String> columns(Connection c, String table) throws SQLException {
        Set<String> out = new LinkedHashSet<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
            while (rs.next()) out.add(rs.getString("name"));
        }
        return out;
    }

    /** A column the file has and this schema no longer does is dropped; one the file lacks gets its default. */
    private void insert(Connection c, String table, Map<String, Object> row, Set<String> known,
                        Map<String, Integer> unreadable) throws SQLException {
        List<String> cols = new ArrayList<>();
        for (String col : row.keySet()) {
            if (known.contains(col) && !excludedColumn(table, col, true)) cols.add(col);
        }
        if (cols.isEmpty()) return;
        StringBuilder sql = new StringBuilder("INSERT INTO \"").append(table).append("\" (");
        for (int i = 0; i < cols.size(); i++) sql.append(i == 0 ? "" : ", ").append('"').append(cols.get(i)).append('"');
        sql.append(") VALUES (").append("?, ".repeat(cols.size() - 1)).append("?)");
        try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < cols.size(); i++) ps.setObject(i + 1, toStore(table, cols.get(i), row.get(cols.get(i)), unreadable));
            ps.executeUpdate();
        }
    }

    private void restoreSettings(Connection c, List<Map<String, Object>> rows, Set<String> known,
                                 Map<String, Integer> unreadable) throws SQLException {
        if (rows.isEmpty()) return;
        Map<String, Object> row = rows.get(0);
        List<String> cols = new ArrayList<>();
        for (String col : row.keySet()) {
            if (known.contains(col) && !excludedColumn(SETTINGS, col, true)) cols.add(col);
        }
        if (cols.isEmpty()) return;
        StringBuilder sql = new StringBuilder("UPDATE settings SET updated_at = ?, updated_by = 'config-import'");
        for (String col : cols) sql.append(", \"").append(col).append("\" = ?");
        try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
            ps.setObject(1, java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
                    .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now()));
            for (int i = 0; i < cols.size(); i++) ps.setObject(i + 2, toStore(SETTINGS, cols.get(i), row.get(cols.get(i)), unreadable));
            ps.executeUpdate();
        }
    }

    private Object toStore(String table, String column, Object v, Map<String, Integer> unreadable) {
        if (v instanceof Map<?, ?> m && m.get(BLOB_KEY) instanceof String s) {
            return Base64.getDecoder().decode(s);
        }
        if (v instanceof Map<?, ?> m && m.get(SECRET_KEY) instanceof String s) {
            if (encryption.isConfigured()) return encryption.encrypt(s);
            // Without a key, other secrets are stored as they are, as this hub does with new ones. A
            // device key is not: the setting "encrypted" promises that none lies readable in the database.
            if (!DEVICE_KEY.equals(table + "." + column)) return s;
            unreadable.merge(DEVICE_KEY, 1, Integer::sum);
            return null;
        }
        // Encrypted by the hub the file comes from: a backup from before 1.9.0, or an export. It is
        // kept even if it cannot be read here, so that adding the old key is enough to read it again.
        if (v instanceof String s && encryption.isEncrypted(s) && readable(s) instanceof String) {
            unreadable.merge(table + "." + column, 1, Integer::sum);
        }
        return v;
    }
}
