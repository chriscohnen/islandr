package de.chriscohnen.islandr.migration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/** BR-049: V116 lifts NOT NULL from {@code settings.wg_subnet}; an existing hub keeps its subnet. */
class V116HubIpv4OptionalTest {

    @Test
    void theSubnetStays_andMayBeRemovedAfterwards(@TempDir Path tmp) throws SQLException {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tmp.resolve("v116.db"));
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").target("115").load().migrate();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("update settings set wg_subnet = '10.77.0.0/24', wg_server_endpoint = 'vpn.example.test:51820'");
        }

        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("select wg_subnet || ' ' || wg_server_endpoint from settings")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("10.77.0.0/24 vpn.example.test:51820");
            }
            assertThat(st.executeUpdate("update settings set wg_subnet = null")).isEqualTo(1);
        }
    }
}
