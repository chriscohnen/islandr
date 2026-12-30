package de.chriscohnen.islandr.firewall;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** How one flow reads as a rule of the forward chain. */
class NftFlowTextTest {

    private static final Flow.PortRange SSH = new Flow.PortRange(22, null);
    private static final Flow.PortRange RANGE = new Flow.PortRange(8000, 8010);

    private static String rule(Flow.Action action, String src, String dst, Flow.Protocol protocol,
                               String egressLabel, Flow.PortRange... ports) {
        return NftFlowText.of(new Flow(action, src, dst, protocol, List.of(ports), "why", egressLabel), "wg0");
    }

    @Test
    void onePort_severalPorts_everyPort() {
        assertThat(rule(Flow.Action.ALLOW, "10.8.0.5", "10.20.0.5", Flow.Protocol.TCP, null, SSH))
                .isEqualTo("    iifname \"wg0\" ip saddr 10.8.0.5 ip daddr 10.20.0.5 tcp dport 22 accept comment \"why\"");
        assertThat(rule(Flow.Action.ALLOW, "10.8.0.5", "10.20.0.5", Flow.Protocol.UDP, null, SSH, RANGE))
                .contains(" udp dport { 22, 8000-8010 } accept ");
        assertThat(rule(Flow.Action.DENY, "10.8.0.5", "10.20.0.5", Flow.Protocol.TCP, null))
                .contains(" ip daddr 10.20.0.5 meta l4proto tcp drop ");
    }

    @Test
    void anyProtocol_andPing_inBothFamilies() {
        assertThat(rule(Flow.Action.ALLOW, "10.8.0.5", "10.20.0.0/24", Flow.Protocol.ANY, null))
                .contains(" ip daddr 10.20.0.0/24 accept ");
        assertThat(rule(Flow.Action.ALLOW, "10.8.0.5", "10.20.0.5", Flow.Protocol.ICMP, null))
                .contains(" icmp type echo-request accept ");
        assertThat(rule(Flow.Action.ALLOW, "fd11::5", "fd12::5", Flow.Protocol.ICMP, null))
                .contains(" ip6 saddr fd11::5 ip6 daddr fd12::5 icmpv6 type echo-request accept ");
    }

    @Test
    void accessToAnExternalSite_isLoggedByARuleOfItsOwn() {
        String text = rule(Flow.Action.ALLOW, "10.8.0.5", "203.0.113.5", Flow.Protocol.TCP, "lap\"top\n1", SSH);
        assertThat(text.lines()).containsExactly(
                "    iifname \"wg0\" ip saddr 10.8.0.5 ip daddr 203.0.113.5 tcp dport 22"
                        + " ct state new limit rate 1/minute log prefix \"islandr-egress laptop 1 \"",
                "    iifname \"wg0\" ip saddr 10.8.0.5 ip daddr 203.0.113.5 tcp dport 22 accept comment \"why\"");
    }
}
