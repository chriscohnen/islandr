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
    private String savedSubnet;
    private String savedSubnet6;

    @BeforeEach
    void remember() {
        QuarkusTransaction.requiringNew().run(() -> {
            var st = settings.get();
            savedWan = st.wanInterface;
            savedSubnet = st.wgSubnet;
            savedSubnet6 = st.wgSubnet6;
        });
    }

    @AfterEach
    void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            Site.delete("name like ?1", MARK + "-%");
            var st = settings.get();
            st.wanInterface = savedWan;
            st.wgSubnet = savedSubnet;
            st.wgSubnet6 = savedSubnet6;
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

    private static String rule(String chain, String... expr) {
        return "{\"rule\":{\"family\":\"ip\",\"table\":\"filter\",\"chain\":\"" + chain
                + "\",\"handle\":1,\"expr\":[" + String.join(",", expr) + "]}}";
    }

    private static String counter() { return "{\"counter\":{\"packets\":1,\"bytes\":1}}"; }
    private static String accept() { return "{\"accept\":null}"; }
    private static String jump(String target) { return "{\"jump\":{\"target\":\"" + target + "\"}}"; }
    private static String meta(String key, String value) {
        return "{\"match\":{\"op\":\"==\",\"left\":{\"meta\":{\"key\":\"" + key + "\"}},\"right\":\"" + value + "\"}}";
    }
    private static String saddr(String addr) {
        return "{\"match\":{\"op\":\"==\",\"left\":{\"payload\":{\"protocol\":\"ip\",\"field\":\"saddr\"}},\"right\":\"" + addr + "\"}}";
    }
    private static String saddrPrefix(String addr, int len) {
        return "{\"match\":{\"op\":\"==\",\"left\":{\"payload\":{\"protocol\":\"ip\",\"field\":\"saddr\"}},"
                + "\"right\":{\"prefix\":{\"addr\":\"" + addr + "\",\"len\":" + len + "}}}}";
    }
    private static String dport(int port) {
        return "{\"match\":{\"op\":\"==\",\"left\":{\"payload\":{\"protocol\":\"tcp\",\"field\":\"dport\"}},\"right\":" + port + "}}";
    }

    /** ufw as iptables-nft writes it on the production hub: FORWARD jumps through ufw-before-forward into ufw-user-forward. */
    private String ufwWith(String... userForwardRules) {
        var items = new java.util.ArrayList<String>(java.util.List.of(
                chain("ip", "filter", "FORWARD", "forward", "drop"),
                chain("ip", "filter", "ufw-before-forward", null, null),
                chain("ip", "filter", "ufw-user-forward", null, null),
                rule("FORWARD", counter(), jump("ufw-before-forward")),
                rule("ufw-before-forward", counter(), jump("ufw-user-forward"))));
        items.addAll(java.util.List.of(userForwardRules));
        return ruleset(items.toArray(String[]::new));
    }

    private void tunnel(String subnet, String subnet6, String wan) {
        QuarkusTransaction.requiringNew().run(() -> {
            var st = settings.get();
            st.wgSubnet = subnet;
            st.wgSubnet6 = subnet6;
            st.wanInterface = wan;
        });
    }

    @Test
    void ufwRouteRuleFromTunnelToUplink_isNotAProblem() {
        tunnel("10.77.140.0/24", null, "eth0");
        // From the production hub: one host's rules and a drop for another come first.
        var r = check.evaluate(ufwWith(
                rule("ufw-user-forward", saddr("10.77.140.16"), counter(), "{\"drop\":null}"),
                rule("ufw-user-forward", meta("iifname", "wg0"), meta("oifname", "eth0"),
                        saddrPrefix("10.77.140.0", 24), counter(), accept())));
        assertThat(r.checked()).isTrue();
        assertThat(r.chains()).isEmpty();
    }

    @Test
    void routeRuleForAnotherUplink_staysAWarning() {
        tunnel("10.77.140.0/24", null, "eth0");
        var r = check.evaluate(ufwWith(rule("ufw-user-forward", meta("iifname", "wg0"), meta("oifname", "eth1"),
                saddrPrefix("10.77.140.0", 24), counter(), accept())));
        assertThat(r.chains()).hasSize(1);
    }

    @Test
    void routeRuleOnlyBetweenTunnelPeers_staysAWarning() {
        tunnel("10.77.140.0/24", null, "eth0");
        var r = check.evaluate(ufwWith(rule("ufw-user-forward", meta("iifname", "wg0"), meta("oifname", "wg0"),
                counter(), accept())));
        assertThat(r.chains()).hasSize(1);
    }

    @Test
    void routeRuleNarrowedToAPort_staysAWarning() {
        tunnel("10.77.140.0/24", null, "eth0");
        var r = check.evaluate(ufwWith(rule("ufw-user-forward", meta("iifname", "wg0"), meta("oifname", "eth0"),
                dport(443), counter(), accept())));
        assertThat(r.chains()).hasSize(1);
    }

    @Test
    void routeRuleFromOnlyOneHost_staysAWarning() {
        tunnel("10.77.140.0/24", null, "eth0");
        var r = check.evaluate(ufwWith(rule("ufw-user-forward", meta("iifname", "wg0"), meta("oifname", "eth0"),
                saddr("10.77.140.16"), counter(), accept())));
        assertThat(r.chains()).hasSize(1);
    }

    @Test
    void routeRuleForAnotherSourceNetwork_staysAWarning() {
        tunnel("10.77.140.0/24", null, "eth0");
        var r = check.evaluate(ufwWith(rule("ufw-user-forward", meta("iifname", "wg0"), meta("oifname", "eth0"),
                saddrPrefix("192.168.0.0", 24), counter(), accept())));
        assertThat(r.chains()).hasSize(1);
    }

    @Test
    void jumpCycle_endsWithoutAnAnswerOfAllow() {
        tunnel("10.77.140.0/24", null, "eth0");
        var r = check.evaluate(ruleset(
                chain("ip", "filter", "FORWARD", "forward", "drop"),
                chain("ip", "filter", "a", null, null),
                rule("FORWARD", counter(), jump("a")),
                rule("a", counter(), jump("a"))));
        assertThat(r.chains()).hasSize(1);
    }

    @Test
    void ip6Chain_isIgnoredWithoutAnIpv6Tunnel() {
        tunnel("10.77.140.0/24", null, "eth0");
        var r = check.evaluate(ruleset(chain("ip6", "filter", "FORWARD", "forward", "drop")));
        assertThat(r.chains()).isEmpty();
    }

    @Test
    void ip6Chain_countsWithAnIpv6Tunnel() {
        tunnel("10.77.140.0/24", "fd00:77::/64", "eth0");
        var r = check.evaluate(ruleset(chain("ip6", "filter", "FORWARD", "forward", "drop")));
        assertThat(r.chains()).hasSize(1);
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
        assertThat(check.refresh(adapter.listRuleset()).checked()).isFalse();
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

        var r = check.refresh(adapter.listRuleset());

        assertThat(r.ufwHints()).anyMatch(h -> h.endsWith("out on ens3 to 203.0.113.0/28") && h.startsWith("ufw route allow in on "));
        assertThat(check.last()).isEqualTo(r);
    }
}
