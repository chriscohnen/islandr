package de.chriscohnen.islandr.migration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * BR-048: V115 lifts NOT NULL from {@code peers.assigned_ip} and makes the IPv6 address unique. Five tables point at {@code peers},
 * three of them with ON DELETE CASCADE, so a migration that rebuilt the table would take their rows
 * along. Runs against a real file with foreign keys enforced, as in production.
 */
class V115PeerIpv4OptionalTest {

    private static DataSource open(Path file) {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + file);
        ds.setEnforceForeignKeys(true);
        return ds;
    }

    private static void migrate(DataSource ds, String target) {
        var config = Flyway.configure().dataSource(ds).locations("classpath:db/migration");
        if (target != null) config.target(target);
        config.load().migrate();
    }

    @Test
    void whatPointsAtAPeerSurvives_andAPeerNeedsNoIpv4(@TempDir Path tmp) throws SQLException {
        DataSource ds = open(tmp.resolve("v115.db"));
        migrate(ds, "114");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("insert into users (id, name, email, created_at) values ('u1','Anna','anna@example.test','2026-01-01')");
            st.execute(peer("p1", "'10.8.0.5'", "null"));
            st.execute("insert into sites (id, name, cidr, gateway_peer_id, created_at) values ('s1','Site','10.30.0.0/24','p1','2026-01-01')");
            st.execute("insert into peer_daily_activity (peer_id, day) values ('p1','2026-01-01')");
            st.execute("insert into peer_schedules (id, peer_id, weekday_mask, active_from, active_to, created_at, updated_at)"
                    + " values ('ps1','p1',127,'08:00','18:00','2026-01-01','2026-01-01')");
            st.execute("insert into peer_self_shares (id, owner_peer_id, target_user_id, port, valid_until, created_at)"
                    + " values ('ss1','p1','u1',22,'2027-01-01','2026-01-01')");
        }

        migrate(ds, null);

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            for (String table : new String[] {"peers", "peer_daily_activity", "peer_schedules", "peer_self_shares"}) {
                assertThat(one(st, "select count(*) from " + table)).as(table).isEqualTo("1");
            }
            assertThat(one(st, "select gateway_peer_id from sites where id = 's1'")).isEqualTo("p1");
            assertThat(one(st, "select assigned_ip from peers where id = 'p1'")).isEqualTo("10.8.0.5");
            assertThat(one(st, "select count(*) from pragma_foreign_key_check")).isEqualTo("0");

            // Two of them: the unique index must not read "no address" as the same address twice.
            st.execute(peer("p2", "null", "'fd11::2'"));
            st.execute(peer("p3", "null", "'fd11::3'"));
            assertThatThrownBy(() -> st.execute(peer("p4", "'10.8.0.5'", "null")))
                    .as("an IPv4 address is still given out once").hasMessageContaining("UNIQUE");
            assertThatThrownBy(() -> st.execute(peer("p5", "null", "'fd11::3'")))
                    .as("and so is an IPv6 address").hasMessageContaining("UNIQUE");
        }
    }

    /** There was no unique index on the IPv6 address before, so an old database may hold one twice.
     *  That must not keep the hub from starting, and nobody may end up without an address. */
    @Test
    void anIpv6AddressGivenOutTwiceStaysWithTheOlderPeer(@TempDir Path tmp) throws SQLException {
        DataSource ds = open(tmp.resolve("v115-twice.db"));
        migrate(ds, "114");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute(peer("a", "'10.8.0.5'", "'fd11::5'"));
            st.execute(peer("b", "'10.8.0.6'", "'fd11::5'"));
            st.execute(peer("c", "'10.8.0.7'", "''"));
            st.execute(peer("d", "'10.8.0.8'", "''"));
            st.execute(peer("e", "'10.8.0.9'", "'fd11::9'"));
            st.execute("update peers set created_at = '2025-01-01' where id = 'b'");
        }

        migrate(ds, null);

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            assertThat(one(st, "select group_concat(id || '=' || coalesce(assigned_ip6, '-'), ' ') from (select * from peers order by id)"))
                    .isEqualTo("a=- b=fd11::5 c=- d=- e=fd11::9");
            assertThat(one(st, "select count(*) from peers where assigned_ip is null")).isEqualTo("0");
        }
    }

    private static String peer(String id, String ip, String ip6) {
        return "insert into peers (id, user_id, name, public_key, assigned_ip, assigned_ip6, created_at) values ('"
                + id + "', null, '" + id + "', 'key-" + id + "', " + ip + ", " + ip6 + ", '2026-01-01')";
    }

    private static String one(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
