package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.admin.ConfigExportDto;
import de.chriscohnen.islandr.admin.ConfigService;
import de.chriscohnen.islandr.audit.AuditLog;
import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.dns.DnsQueryHandler;
import de.chriscohnen.islandr.firewall.RuleBuilder;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * BR-051: the switch for sharing a port with a colleague governs the shares that exist, not only
 * new ones. Before, a share made shortly before the switch went off stayed open for up to a week,
 * and its owner could no longer revoke it, because the portal hides the dialog.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class PeerSelfShareSwitchTest {

    private static final String OWNER_IP = "10.8.0.141", COLLEAGUE_IP = "10.8.0.142", ZONE = "share.test";
    private static final Instant TOMORROW = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);
    private static final Instant YESTERDAY = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);

    @Inject RuleBuilder rules;
    @Inject DnsQueryHandler dns;
    @Inject ConfigService config;

    private String owner, colleague, device;

    @BeforeEach
    void twoPeople() {
        cleanup();
        QuarkusTransaction.requiringNew().run(() -> {
            owner = user("switch-owner");
            colleague = user("switch-colleague");
            device = peer(owner, "switch-laptop", OWNER_IP);
            peer(colleague, "switch-phone", COLLEAGUE_IP);
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            s.peerSelfShareEnabled = true;
            s.dnsResolverEnabled = true;
            s.dnsResolverZone = ZONE;
            s.dnsResolveAllResourcesAndPeers = false;
        });
    }

    @AfterEach
    void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            Peer.delete("name like 'switch-%'"); // cascades peer_self_shares
            User.delete("name like 'switch-%'");
            AuditLog.delete("action = 'peer.shares_ended'");
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            s.peerSelfShareEnabled = false;
            s.dnsResolverEnabled = false;
            s.dnsResolverZone = null;
        });
    }

    @Test
    void switchingOff_endsEveryRunningShare_andTheAuditSaysHowMany() {
        String one = share(3000, TOMORROW, null), two = share(3001, TOMORROW, null);
        String expired = share(3002, YESTERDAY, null), revoked = share(3003, TOMORROW, YESTERDAY);
        assertThat(sharedPorts()).containsExactlyInAnyOrder("3000", "3001");
        assertThat(colleagueResolvesTheLaptop()).isTrue();

        save(false);

        assertThat(sharedPorts()).isEmpty();
        assertThat(colleagueResolvesTheLaptop()).isFalse();
        assertThat(revokedAt(one)).isNotNull();
        assertThat(revokedAt(two)).isNotNull();
        assertThat(revokedAt(expired)).as("one that had run out keeps its own ending").isNull();
        assertThat(revokedAt(revoked)).as("one revoked before keeps its date").isEqualTo(YESTERDAY);
        assertThat(endings()).singleElement().satisfies(a -> {
            assertThat(a.metaJson).contains("\"count\":2");
            assertThat(a.actor).isEqualTo("admin");
        });
    }

    @Test
    void switchingOnAgain_bringsNoneBack() {
        share(3000, TOMORROW, null);
        save(false);
        save(true);
        assertThat(sharedPorts()).isEmpty();
        assertThat(endings()).hasSize(1);
    }

    @Test
    void savingOtherSettings_leavesSharesAlone() {
        share(3000, TOMORROW, null);
        save(true);
        assertThat(sharedPorts()).containsExactly("3000");
        assertThat(endings()).isEmpty();
    }

    @Test
    void switchingOffWithoutAnyShare_writesNoEntryForIt() {
        save(false);
        assertThat(endings()).isEmpty();
    }

    /** A hub updated from an older version: switched off long ago, the share still in the table. */
    @Test
    void aShareLeftOverFromBefore_opensNothing_andSwitchingOnDoesNotReviveIt() {
        String left = share(3000, TOMORROW, null);
        QuarkusTransaction.requiringNew().run(() ->
                Settings.<Settings>findById(Settings.SINGLETON_ID).peerSelfShareEnabled = false);
        assertThat(sharedPorts()).isEmpty();
        assertThat(colleagueResolvesTheLaptop()).isFalse();
        assertThat(QuarkusTransaction.requiringNew().call(() ->
                PeerSelfShare.liveCountsByOwnerPeerIds(List.of(device), Instant.now()))).isEmpty();

        save(true);
        assertThat(sharedPorts()).isEmpty();
        assertThat(revokedAt(left)).isNotNull();
    }

    @Test
    void anImportThatSwitchesItOff_leavesNoShareOpen() {
        share(3000, TOMORROW, null);
        ConfigExportDto.Export on = QuarkusTransaction.requiringNew().call(() -> config.export(false));
        QuarkusTransaction.requiringNew().run(() ->
                Settings.<Settings>findById(Settings.SINGLETON_ID).peerSelfShareEnabled = false);
        ConfigExportDto.Export off = QuarkusTransaction.requiringNew().call(() -> config.export(false));
        QuarkusTransaction.requiringNew().run(() -> config.importConfig(on));
        assertThat(sharedPorts()).as("the file carries the share and the switch that allows it").containsExactly("3000");

        QuarkusTransaction.requiringNew().run(() -> config.importConfig(off));
        assertThat(sharedPorts()).isEmpty();
        save(true);
        assertThat(sharedPorts()).isEmpty();
    }

    // ── helpers ──

    private List<String> sharedPorts() {
        String ruleset = QuarkusTransaction.requiringNew().call(() -> rules.build().rulesetText());
        return Pattern.compile("ip daddr " + Pattern.quote(OWNER_IP) + " tcp dport (\\d+) .*islandr:self-share")
                .matcher(ruleset).results().map(m -> m.group(1)).toList();
    }

    private boolean colleagueResolvesTheLaptop() {
        return QuarkusTransaction.requiringNew().call(() -> dns.resolve("switch-laptop." + ZONE, COLLEAGUE_IP))
                instanceof DnsQueryHandler.Resolution.Answer;
    }

    private static void save(boolean enabled) {
        Map<String, Object> body = new HashMap<>(given().when().get("/api/v1/settings").then().statusCode(200)
                .extract().jsonPath().getMap(""));
        body.put("peerSelfShareEnabled", enabled);
        given().contentType("application/json").body(body).when().put("/api/v1/settings").then().statusCode(200);
    }

    private String share(int port, Instant until, Instant revoked) {
        return QuarkusTransaction.requiringNew().call(() -> {
            PeerSelfShare s = PeerSelfShare.createNew(device, colleague, port, until);
            s.revokedAt = revoked;
            s.persist();
            return s.id;
        });
    }

    private static Instant revokedAt(String id) {
        return QuarkusTransaction.requiringNew().call(() -> PeerSelfShare.<PeerSelfShare>findById(id).revokedAt);
    }

    private static List<AuditLog> endings() {
        return QuarkusTransaction.requiringNew().call(() -> AuditLog.list("action", "peer.shares_ended"));
    }

    private static String user(String name) {
        User u = User.createNew(name, name + "@example.test");
        u.persist();
        return u.id;
    }

    private static String peer(String userId, String name, String ip) {
        Peer p = Peer.createNew(userId, name, (UUID.randomUUID() + "" + UUID.randomUUID()).replace("-", "").substring(0, 43) + "=", ip);
        p.persist();
        return p.id;
    }
}
