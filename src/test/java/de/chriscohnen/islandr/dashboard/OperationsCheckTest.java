package de.chriscohnen.islandr.dashboard;

import de.chriscohnen.islandr.acl.EdgeHub;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.backup.BackupConfig;
import de.chriscohnen.islandr.firewall.FirewallState;
import de.chriscohnen.islandr.firewall.RulesetDriftCheck;
import de.chriscohnen.islandr.identity.OidcProvider;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.proxy.EnforcementStatus;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.tls.SelfSignedCert;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * ux-dashboard-operations: the dashboard names what is never normal, and only that. A line
 * that is wrong now and then is a line nobody reads, so half of these tests are about silence.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class OperationsCheckTest {

    private static final String MARK = "Opscheck-";

    @Inject EnforcementStatus enforcement;

    private final String tag = MARK + UUID.randomUUID().toString().substring(0, 8);
    private String backupBefore, tlsModeBefore, tlsCertBefore, firewallBefore;
    private boolean dryRunBefore;
    private int lastIp;

    @BeforeEach
    void setUp() {
        enforcement.markActive();
        tx(() -> {
            wipe();
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            tlsModeBefore = s.tlsMode;
            tlsCertBefore = s.tlsCertPem;
            dryRunBefore = s.firewallDryRun;
            s.firewallDryRun = false;
            firewallBefore = FirewallState.get().lastStatus;
            FirewallState.get().lastStatus = FirewallState.OK;
            backup("off", null, null, null);
        });
    }

    @AfterEach
    void tearDown() {
        enforcement.markActive();
        tx(() -> {
            wipe();
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            s.tlsMode = tlsModeBefore;
            s.tlsCertPem = tlsCertBefore;
            s.firewallDryRun = dryRunBefore;
            FirewallState.get().lastStatus = firewallBefore;
            backup("off", null, null, null);
            OidcProvider ms = microsoft();
            ms.enabled = false;
            ms.authMethod = OidcProvider.AUTH_SECRET;
            ms.certNotAfter = null;
        });
    }

    private static void tx(Runnable r) {
        QuarkusTransaction.requiringNew().run(r);
    }

    private static void wipe() {
        Site.delete("name like ?1", MARK + "%");
        Peer.delete("name like ?1", MARK + "%");
        EdgeHub.delete("name like ?1", MARK + "%");
    }

    private static OidcProvider microsoft() {
        return OidcProvider.find("providerKey", OidcProvider.MICROSOFT).firstResult();
    }

    private static void backup(String schedule, Instant since, Instant lastRun, Boolean ok) {
        BackupConfig c = BackupConfig.findById(BackupConfig.SINGLETON_ID);
        if (c == null) {
            c = new BackupConfig();
            c.persist();
        }
        c.schedule = schedule;
        c.scheduleTime = LocalTime.now(ZoneId.systemDefault()).minusHours(3).truncatedTo(ChronoUnit.MINUTES).toString();
        c.scheduleSince = since;
        c.lastRunAt = lastRun;
        c.lastRunOk = ok;
    }

    private static Instant ago(Duration d) {
        return Instant.now().minus(d);
    }

    private static Instant in(int days) {
        return Instant.now().plus(Duration.ofDays(days));
    }

    /** A gateway and the network behind it. */
    private void gateway(String suffix, Instant lastSeen, boolean enabled, String edgeHubId) {
        tx(() -> {
            byte[] key = new byte[32];
            new java.security.SecureRandom().nextBytes(key);
            Peer p = Peer.createNew(null, tag + suffix, Base64.getEncoder().encodeToString(key),
                    "10.10.78." + ++lastIp);
            p.type = "site";
            p.enabled = enabled;
            p.lastSeenAt = lastSeen;
            p.edgeHubId = edgeHubId;
            p.persistentKeepalive = 25;
            p.persist();
            Site s = Site.createNew(tag + suffix, "10.188.0.0/24", null);
            s.gatewayPeerId = p.id;
            s.persist();
        });
    }

    private String edge(Instant lastSync, boolean enabled) {
        return QuarkusTransaction.requiringNew().call(() -> {
            EdgeHub e = EdgeHub.createNew(tag + "-edge" + ++lastIp, 1.0, 1.0, null);
            e.lastSyncAt = lastSync;
            e.enabled = enabled;
            e.persist();
            return e.id;
        });
    }

    private List<Map<String, Object>> items() {
        return given().when().get("/api/v1/dashboard/operations").then().statusCode(200).extract().path("items");
    }

    private List<String> checked() {
        return given().when().get("/api/v1/dashboard/operations").then().statusCode(200).extract().path("checked");
    }

    private List<Map<String, Object>> items(String kind) {
        return items().stream().filter(i -> kind.equals(i.get("kind"))).toList();
    }

    /** Other test classes leave networks behind; only this test's count. */
    private List<Map<String, Object>> mine(String kind) {
        return items(kind).stream().filter(i -> String.valueOf(i.get("name")).contains(tag)).toList();
    }

    // -- gateways -------------------------------------------------------------

    @Test
    void anOfflineGateway_isNamed_withItsNetworksAndLastContact() {
        gateway("a", ago(Duration.ofHours(3)), true, null);
        tx(() -> {
            Site second = Site.createNew(tag + "b", "10.189.0.0/24", null);
            second.gatewayPeerId = Peer.<Peer>find("name", tag + "a").firstResult().id;
            second.persist();
        });

        assertThat(mine("gateway_offline")).as("one gateway, one line").hasSize(1);
        Map<String, Object> item = mine("gateway_offline").get(0);
        assertThat(item.get("name")).isEqualTo(tag + "a, " + tag + "b");
        assertThat(item.get("peer")).isEqualTo(tag + "a");
        assertThat(Instant.parse((String) item.get("since"))).isBefore(ago(Duration.ofHours(2)));
        assertThat(checked()).contains("gateways");
    }

    @Test
    void aGatewayThatNeverConnected_isOfflineToo() {
        gateway("a", null, true, null);
        assertThat(mine("gateway_offline")).hasSize(1).first().satisfies(i -> assertThat(i.get("since")).isNull());
    }

    @Test
    void aLiveOrDisabledGateway_isNoNews() {
        gateway("live", ago(Duration.ofMinutes(2)), true, null);
        gateway("off", ago(Duration.ofDays(9)), false, null);
        assertThat(mine("gateway_offline")).isEmpty();
    }

    @Test
    void aGatewayWithoutKeepalive_isSilentByDesign() {
        gateway("quiet", ago(Duration.ofHours(3)), true, null);
        tx(() -> Peer.<Peer>find("name", tag + "quiet").firstResult().persistentKeepalive = 0);
        assertThat(mine("gateway_offline")).isEmpty();

        tx(() -> Peer.<Peer>find("name", tag + "quiet").firstResult().persistentKeepalive = 3600);
        assertThat(mine("gateway_offline")).as("due every hour, silent for three").hasSize(1);
        tx(() -> Peer.<Peer>find("name", tag + "quiet").firstResult().lastSeenAt = ago(Duration.ofMinutes(40)));
        assertThat(mine("gateway_offline")).as("due every hour, silent for 40 minutes").isEmpty();
    }

    @Test
    void aGatewayBehindAnEdge_countsOnlyWhileTheEdgeReports() {
        String silent = edge(ago(Duration.ofHours(1)), true);
        gateway("silent", ago(Duration.ofHours(1)), true, silent);
        tx(() -> Site.<Site>find("name", tag + "silent").firstResult().edgeHubId = silent); // follows its gateway
        assertThat(mine("gateway_offline")).as("nobody can know").isEmpty();
        assertThat(mine("edge_stale")).as("the edge is the news").hasSize(1);

        tx(() -> EdgeHub.<EdgeHub>findById(silent).lastSyncAt = Instant.now());
        assertThat(mine("gateway_offline")).hasSize(1);
        assertThat(mine("edge_stale")).isEmpty();
    }

    /** The network names the edge, the gateway was never moved there. */
    @Test
    void aGatewayOfANetworkAtAnEdge_isNotSeenHere_soNothingIsSaid() {
        String unreported = edge(null, true);
        String reporting = edge(Instant.now(), true);
        gateway("never", null, true, null);
        gateway("moved", ago(Duration.ofDays(40)), true, null);
        gateway("both", null, true, null);
        tx(() -> {
            Site.<Site>find("name", tag + "never").firstResult().edgeHubId = unreported;
            Site.<Site>find("name", tag + "moved").firstResult().edgeHubId = reporting;
            Site atEdge = Site.createNew(tag + "both-edge", "10.189.0.0/24", null);
            atEdge.gatewayPeerId = Peer.<Peer>find("name", tag + "both").firstResult().id;
            atEdge.edgeHubId = unreported;
            atEdge.persist();
        });
        assertThat(mine("gateway_offline")).extracting(i -> i.get("name"))
                .as("only the network this hub serves itself").containsExactly(tag + "both");
    }

    @Test
    void anUnreachableHubSide_isTheNews_notEveryGateway() {
        gateway("a", ago(Duration.ofHours(3)), true, null);
        enforcement.markUnavailable("proxy socket absent");
        assertThat(mine("gateway_offline")).isEmpty();
        assertThat(items("enforcement_unavailable")).hasSize(1);
    }

    // -- edges ----------------------------------------------------------------

    @Test
    void anEdgeWithoutAnAgent_orSwitchedOffAndEmpty_isNoNews() {
        edge(null, true);
        edge(ago(Duration.ofDays(2)), false);
        assertThat(mine("edge_stale")).isEmpty();
    }

    /** BR-047: switching an edge off only stops offering it. What dials in there still depends on it. */
    @Test
    void anEdgeSwitchedOff_isStillWatched_whileSomethingDialsInThere() {
        String silent = edge(ago(Duration.ofHours(1)), false);
        gateway("left", ago(Duration.ofHours(1)), true, silent);
        assertThat(mine("edge_stale")).hasSize(1);

        tx(() -> Peer.<Peer>find("name", tag + "left").<Peer>firstResult().enabled = false);
        assertThat(mine("edge_stale")).as("nobody left there").isEmpty();
    }

    // -- firewall -------------------------------------------------------------

    @Test
    void aFailedFirewall_isNamed() {
        assertThat(items("firewall_failed")).isEmpty();
        assertThat(checked()).contains("firewall");
        tx(() -> FirewallState.get().lastStatus = FirewallState.FAILED);
        assertThat(items("firewall_failed")).hasSize(1);
    }

    @Test
    void aPausedFirewall_isNotCalledChecked() {
        tx(() -> {
            Settings.<Settings>findById(Settings.SINGLETON_ID).firewallDryRun = true;
            FirewallState.get().lastStatus = FirewallState.FAILED;
        });
        assertThat(items("firewall_failed")).isEmpty();
        assertThat(checked()).doesNotContain("firewall");
    }

    @Test
    void rulesChangedOutsideIslandr_areNamed() {
        String[] state = {"unchanged"};
        QuarkusMock.installMockForType(new RulesetDriftCheck() {
            @Override
            public Result last() {
                return new Result(state[0], Instant.now(), false, 1, 0, List.of());
            }
        }, RulesetDriftCheck.class);
        assertThat(items("firewall_drift")).isEmpty();
        state[0] = RulesetDriftCheck.CHANGED;
        assertThat(items("firewall_drift")).hasSize(1);
    }

    // -- backup ---------------------------------------------------------------

    @Test
    void withoutASchedule_aFailedTestRunIsNoNews() {
        tx(() -> backup("off", null, ago(Duration.ofDays(3)), false));
        assertThat(items("backup_failed")).isEmpty();
        assertThat(checked()).doesNotContain("backup");
    }

    @Test
    void aFailedBackup_isNamed() {
        tx(() -> backup("daily", ago(Duration.ofDays(9)), ago(Duration.ofHours(2)), false));
        assertThat(items("backup_failed")).hasSize(1);
        assertThat(items("backup_overdue")).isEmpty();
        assertThat(checked()).contains("backup");
    }

    @Test
    void aBackupThatDidNotRun_isOverdue_onceTheSlotIsAnHourGone() {
        tx(() -> backup("daily", ago(Duration.ofDays(9)), ago(Duration.ofDays(4)), true)); // the slot was 3 h ago
        assertThat(items("backup_overdue")).hasSize(1);

        tx(() -> backup("daily", ago(Duration.ofDays(9)), ago(Duration.ofHours(2)), true));
        assertThat(items("backup_overdue")).isEmpty();
        assertThat(items("backup_failed")).isEmpty();
    }

    @Test
    void aBackupWhoseSlotJustPassed_isNotOverdueYet() {
        tx(() -> {
            backup("daily", ago(Duration.ofDays(9)), ago(Duration.ofHours(20)), true);
            BackupConfig.<BackupConfig>findById(BackupConfig.SINGLETON_ID).scheduleTime =
                    LocalTime.now(ZoneId.systemDefault()).minusMinutes(30).truncatedTo(ChronoUnit.MINUTES).toString();
        });
        assertThat(items("backup_overdue")).isEmpty();
    }

    // -- certificates ---------------------------------------------------------

    private static void console(String mode, int days) throws Exception {
        String pem = SelfSignedCert.generateRsa("ops.example.test", 2048, days).certPem();
        tx(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            s.tlsMode = mode;
            s.tlsCertPem = pem;
        });
    }

    @Test
    void theConsoleCertificate_isNamed_inItsLast30Days() throws Exception {
        console("managed", 40);
        assertThat(items("console_certificate")).isEmpty();
        assertThat(checked()).contains("certificates");

        console("managed", 20);
        assertThat(items("console_certificate")).hasSize(1).first()
                .satisfies(i -> assertThat(Instant.parse((String) i.get("until"))).isBefore(in(21)));
    }

    @Test
    void anAcmeCertificate_isNews_onlyWhenItsRenewalKeepsFailing() throws Exception {
        console("acme", 29); // renewed at 30 days, one try a day
        assertThat(items("console_certificate")).isEmpty();
        console("acme", 20);
        assertThat(items("console_certificate")).hasSize(1);
    }

    @Test
    void theEntraCertificate_countsWhileItIsUsedToSignIn() {
        tx(() -> {
            OidcProvider ms = microsoft();
            ms.enabled = true;
            ms.authMethod = OidcProvider.AUTH_CERTIFICATE;
            ms.certNotAfter = in(12);
        });
        assertThat(items("entra_certificate")).hasSize(1);

        tx(() -> microsoft().authMethod = OidcProvider.AUTH_SECRET);
        assertThat(items("entra_certificate")).isEmpty();
    }

    // -- the page -------------------------------------------------------------

    @Test
    void theDashboardCarriesTheSameList() {
        gateway("a", ago(Duration.ofHours(3)), true, null);
        List<Map<String, Object>> onPage = given().when().get("/api/v1/dashboard").then().statusCode(200)
                .extract().path("operations.items");
        assertThat(onPage).isEqualTo(items());
    }
}
