package de.chriscohnen.islandr.firewall;

import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.acl.SiteDto;
import de.chriscohnen.islandr.acl.SiteService;
import de.chriscohnen.islandr.settings.SettingsService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** egress-foreign-forward-preflight: other firewalls on the forward hook that can still drop what Islandr accepts. */
@QuarkusTest
class ForeignForwardCheckTest {

    private static final String MARK = "ffc";

    @Inject ForeignForwardCheck check;
    @Inject SiteService sites;
    @Inject SettingsService settings;
    @Inject NftablesAdapter adapter;

    private String savedWan;

    @BeforeEach
    void remember() {
        savedWan = QuarkusTransaction.requiringNew().call(() -> settings.get().wanInterface);
    }

    @AfterEach
    void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            Site.delete("name like ?1", MARK + "-%");
            settings.get().wanInterface = savedWan;
        });
        mock().rulesetJson = null;
    }

    private MockNftablesAdapter mock() {
        return (MockNftablesAdapter) io.quarkus.arc.ClientProxy.unwrap(adapter);
    }

    private static String chain(String family, String table, String name, String hook, String policy) {
        return "{\"chain\":{\"family\":\"" + family + "\",\"table\":\"" + table + "\",\"name\":\"" + name
                + "\",\"handle\":1" + (hook == null ? "" : ",\"type\":\"filter\",\"hook\":\"" + hook + "\",\"prio\":0,\"policy\":\"" + policy + "\"") + "}}";
    }

    private static String ruleset(String... items) {
        return "{\"nftables\":[{\"metainfo\":{\"version\":\"1.0.9\"}}," + String.join(",", items) + "]}";
    }

    @Test
    void nothingForeign_isCheckedAndEmpty() {
        var r = check.evaluate(ruleset(chain("inet", "islandr", "forward", "forward", "drop")));
        assertThat(r.checked()).isTrue();
        assertThat(r.chains()).isEmpty();
    }

    @Test
    void acceptPolicyChain_isNotAProblem() {
        var r = check.evaluate(ruleset(chain("ip", "filter", "FORWARD", "forward", "accept")));
        assertThat(r.chains()).isEmpty();
    }

    @Test
    void ufw_isRecognisedByItsChains() {
        var r = check.evaluate(ruleset(
                chain("ip", "filter", "FORWARD", "forward", "drop"),
                chain("ip", "filter", "ufw-before-forward", null, null)));
        assertThat(r.checked()).isTrue();
        assertThat(r.chains()).hasSize(1);
        assertThat(r.chains().get(0).kind()).isEqualTo("ufw");
    }

    @Test
    void docker_isRecognisedByItsChains() {
        var r = check.evaluate(ruleset(
                chain("ip", "filter", "FORWARD", "forward", "drop"),
                chain("ip", "filter", "DOCKER-USER", null, null)));
        assertThat(r.chains().get(0).kind()).isEqualTo("docker");
    }

    @Test
    void unknownDroppingChain_isOther() {
        var r = check.evaluate(ruleset(chain("inet", "fw", "fwd", "forward", "drop")));
        assertThat(r.chains().get(0).kind()).isEqualTo("other");
    }

    @Test
    void unreadable_claimsNothing() {
        assertThat(check.evaluate("not json").checked()).isFalse();
        mock().rulesetJson = null;
        assertThat(check.refresh().checked()).isFalse();
    }

    @Test
    void ufw_withExternalSite_getsTheReadyCommand() {
        QuarkusTransaction.requiringNew().run(() -> {
            settings.get().wanInterface = "ens3";
            sites.create(new SiteDto.UpsertRequest(MARK + "-" + UUID.randomUUID(), "203.0.113.0/28",
                    null, null, null, null, null, Site.KIND_EXTERNAL));
        });
        mock().rulesetJson = ruleset(
                chain("ip", "filter", "FORWARD", "forward", "drop"),
                chain("ip", "filter", "ufw-user-forward", null, null));

        var r = check.refresh();

        assertThat(r.ufwHints()).anyMatch(h -> h.endsWith("out on ens3 to 203.0.113.0/28") && h.startsWith("ufw route allow in on "));
        assertThat(check.last()).isEqualTo(r);
    }
}
