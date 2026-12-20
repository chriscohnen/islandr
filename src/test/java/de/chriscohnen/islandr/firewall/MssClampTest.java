package de.chriscohnen.islandr.firewall;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** egress-mss-clamp: the forward chain clamps the MSS of every SYN on wg0, ahead of the conntrack rule. */
@QuarkusTest
class MssClampTest {

    @Inject RuleBuilder builder;

    @Test
    void clampRulesComeBeforeConntrackAndWithoutAnyExternalSite() {
        String text = builder.build().rulesetText();
        int clampIn = text.indexOf("islandr:mss-clamp in v4");
        int clampOut = text.indexOf("islandr:mss-clamp out v6");
        int conntrack = text.indexOf("ct state established,related accept");
        assertThat(clampIn).isPositive();
        assertThat(clampOut).isPositive();
        assertThat(clampIn).isLessThan(conntrack);
        assertThat(clampOut).isLessThan(conntrack);
        assertThat(text).contains("tcp flags & (syn | rst) == syn");
    }

    @Test
    void mssIsTheMtuMinusHeaders_perFamily() {
        // test profile has no /sys/class/net/<wg>/mtu: the fallback 1420 applies
        String text = builder.build().rulesetText();
        assertThat(text).contains("meta nfproto ipv4 tcp flags & (syn | rst) == syn tcp option maxseg size > 1380 tcp option maxseg size set 1380");
        assertThat(text).contains("meta nfproto ipv6 tcp flags & (syn | rst) == syn tcp option maxseg size > 1360 tcp option maxseg size set 1360");
        assertThat(WgMtu.mssV4(1240)).isEqualTo(1200);
        assertThat(WgMtu.mssV6(1240)).isEqualTo(1180);
    }

    @Test
    void mtuFileTextIsParsedOrFallsBack() {
        assertThat(WgMtu.parse("1240\n")).isEqualTo(1240);
        assertThat(WgMtu.parse("")).isEqualTo(WgMtu.FALLBACK);
        assertThat(WgMtu.parse("abc")).isEqualTo(WgMtu.FALLBACK);
        assertThat(WgMtu.parse("12")).isEqualTo(WgMtu.FALLBACK);
        assertThat(WgMtu.parse(null)).isEqualTo(WgMtu.FALLBACK);
    }
}
