package de.chriscohnen.islandr.admin;

import de.chriscohnen.islandr.acl.Resource;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.firewall.RuleBuilder;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * rev-import-validation: the table import wrote rows raw, without the validators the API runs, and
 * {@code RuleBuilder} put what it found into the ruleset text. A prepared file could therefore
 * write its own nftables lines (applied as root) or make nft reject the file. Two layers now: the
 * import refuses such a file whole, and the builder writes only literals even if a row got in by
 * another way.
 */
@QuarkusTest
class ConfigImportValidationTest {

    @Inject ConfigService configService;
    @Inject ConfigTables tables;
    @Inject RuleBuilder builder;
    @PersistenceContext EntityManager em;

    private static final String EVIL = "10.0.0.5 accept comment \"x\" } ; flush ruleset ; #";

    @AfterEach
    void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            em.createNativeQuery("DELETE FROM resource_ports WHERE resource_id IN (SELECT id FROM resources WHERE name LIKE 'val-%')").executeUpdate();
            em.createNativeQuery("DELETE FROM resources WHERE name LIKE 'val-%'").executeUpdate();
            em.createNativeQuery("DELETE FROM sites WHERE name LIKE 'Val-%'").executeUpdate();
        });
    }

    private ConfigExportDto.Export fileWith(String table, Map<String, Object> row) {
        Map<String, List<Map<String, Object>>> dump = QuarkusTransaction.requiringNew().call(() -> tables.dump(false));
        Map<String, List<Map<String, Object>>> copy = new java.util.LinkedHashMap<>(dump);
        copy.put(table, new java.util.ArrayList<>(List.of(row)));
        return new ConfigExportDto.Export("3", java.time.Instant.now(), "test", false,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, copy);
    }

    private Map<String, Object> resourceRow(String ip) {
        String x = UUID.randomUUID().toString().substring(0, 8);
        Site site = QuarkusTransaction.requiringNew().call(() -> {
            Site s = Site.createNew("Val-" + x, "10.66." + (int) (Math.random() * 200) + ".0/24", null);
            s.persist();
            return s;
        });
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("id", UUID.randomUUID().toString());
        row.put("site_id", site.id);
        row.put("name", "val-" + x);
        row.put("ip", ip);
        row.put("type", "computer");
        row.put("created_at", "2026-12-18 10:00:00.000");
        return row;
    }

    @Test
    void aResourceAddressThatIsNotALiteralRefusesTheWholeImport() {
        ConfigExportDto.Export file = fileWith("resources", resourceRow(EVIL));

        assertThatThrownBy(() -> QuarkusTransaction.requiringNew().run(() -> configService.importConfig(file)))
                .isInstanceOf(BadRequestException.class);
        long rows = QuarkusTransaction.requiringNew().call(() -> Resource.count("name like 'val-%'"));
        assertThat(rows).as("nothing was written").isZero();
    }

    @Test
    void theMessageNamesTheColumnAndNeverEchoesTheValue() {
        ConfigExportDto.Export file = fileWith("resources", resourceRow(EVIL));

        assertThatThrownBy(() -> QuarkusTransaction.requiringNew().run(() -> configService.importConfig(file)))
                .hasMessageContaining("resources.ip")
                .hasMessageNotContaining("flush ruleset");
    }

    @Test
    void aSiteRangeThatIsNotACidrRefusesTheImport() {
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("id", UUID.randomUUID().toString());
        row.put("name", "Val-" + UUID.randomUUID().toString().substring(0, 8));
        row.put("cidr", "10.1.0.0/24 accept ; flush ruleset");
        row.put("created_at", "2026-12-18 10:00:00.000");
        row.put("updated_at", "2026-12-18 10:00:00.000");
        ConfigExportDto.Export file = fileWith("sites", row);

        assertThatThrownBy(() -> QuarkusTransaction.requiringNew().run(() -> configService.importConfig(file)))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void aPortTransportOutsideTcpUdpBothRefusesTheImport() {
        Map<String, Object> res = resourceRow("10.66.1.5");
        Map<String, Object> port = new java.util.LinkedHashMap<>();
        port.put("id", UUID.randomUUID().toString());
        port.put("resource_id", res.get("id"));
        port.put("port", 22);
        port.put("transport", "tcp accept ; flush ruleset");
        port.put("protocol", "ssh");
        port.put("created_at", "2026-12-18 10:00:00.000");
        ConfigExportDto.Export file = fileWith("resource_ports", port);

        assertThatThrownBy(() -> QuarkusTransaction.requiringNew().run(() -> configService.importConfig(file)))
                .isInstanceOf(RuntimeException.class);  // the table's own CHECK refuses it first; either way the file is refused whole
    }

    @Test
    void theBuilderWritesNoRulesForAResourceThatGotInAnyway() {
        String x = UUID.randomUUID().toString().substring(0, 8);
        QuarkusTransaction.requiringNew().run(() -> {
            Site s = Site.createNew("Val-" + x, "10.67." + (int) (Math.random() * 200) + ".0/24", null);
            s.persist();
            em.createNativeQuery("INSERT INTO resources (id, site_id, name, ip, type, created_at) VALUES (?1,?2,?3,?4,'computer','2026-12-18 10:00:00.000')")
                    .setParameter(1, UUID.randomUUID().toString()).setParameter(2, s.id)
                    .setParameter(3, "val-" + x).setParameter(4, EVIL).executeUpdate();
        });

        String text = QuarkusTransaction.requiringNew().call(() -> builder.build().rulesetText());

        assertThat(text).doesNotContain("flush ruleset").doesNotContain("x\" }");
    }

    // ── BR-049: a hub has a tunnel subnet, also after a restore ──

    private ConfigExportDto.Export settingsWith(String subnet, String subnet6) {
        Map<String, Object> row = new java.util.LinkedHashMap<>(
                QuarkusTransaction.requiringNew().call(() -> tables.dump(false)).get("settings").get(0));
        row.put("wg_subnet", subnet);
        row.put("wg_subnet6", subnet6);
        return fileWith("settings", row);
    }

    private static String subnets() {
        return QuarkusTransaction.requiringNew().call(() -> {
            var s = de.chriscohnen.islandr.settings.Settings.<de.chriscohnen.islandr.settings.Settings>findById(
                    de.chriscohnen.islandr.settings.Settings.SINGLETON_ID);
            return s.wgSubnet + " " + s.wgSubnet6;
        });
    }

    @Test
    void settingsWithoutAnyTunnelSubnetRefuseTheImport() {
        String before = subnets();
        for (String none : new String[] {null, ""}) {
            ConfigExportDto.Export file = settingsWith(none, none);
            assertThatThrownBy(() -> QuarkusTransaction.requiringNew().run(() -> configService.importConfig(file)))
                    .isInstanceOf(BadRequestException.class).hasMessageContaining("subnet");
        }
        assertThat(subnets()).isEqualTo(before);
    }

    @Test
    void aHubWithoutIpv4IsRestoredAsOne() {
        ConfigExportDto.Export before = fileWith("settings", new java.util.LinkedHashMap<>(
                QuarkusTransaction.requiringNew().call(() -> tables.dump(true)).get("settings").get(0)));
        try {
            QuarkusTransaction.requiringNew().run(() -> configService.importConfig(settingsWith(null, "fd49::/64")));
            assertThat(subnets()).isEqualTo("null fd49::/64");
        } finally {
            QuarkusTransaction.requiringNew().run(() -> configService.importConfig(before));
        }
    }
}
