package de.chriscohnen.islandr.validation;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** rev-import-validation: what may be written into a firewall rule is an IP literal, never a name. */
class IpLiteralTest {

    @Test
    void ordinaryAddressesPass() {
        assertThat(IpLiteral.isIp("10.8.0.5")).isTrue();
        assertThat(IpLiteral.isIp("255.255.255.255")).isTrue();
        assertThat(IpLiteral.isIp("fd11::5")).isTrue();
        assertThat(IpLiteral.isIp("2001:db8:0:0:0:0:0:1")).isTrue();
        assertThat(IpLiteral.isIp("::1")).isTrue();
    }

    @Test
    void hostNamesAndAnythingElseFail() {
        assertThat(IpLiteral.isIp("localhost")).isFalse();
        assertThat(IpLiteral.isIp("example.com")).isFalse();
        assertThat(IpLiteral.isIp("10.0.0.5 accept")).isFalse();
        assertThat(IpLiteral.isIp("10.0.0.5\n")).isFalse();
        assertThat(IpLiteral.isIp("10.0.0.5; flush ruleset")).isFalse();
        assertThat(IpLiteral.isIp("10.0.0.256")).isFalse();
        assertThat(IpLiteral.isIp("10.0.0")).isFalse();
        assertThat(IpLiteral.isIp("010.0.0.1x")).isFalse();
        assertThat(IpLiteral.isIp("fe80::1%eth0")).isFalse();
        assertThat(IpLiteral.isIp("")).isFalse();
        assertThat(IpLiteral.isIp(null)).isFalse();
    }

    @Test
    void cidrsNeedALiteralAndAPrefixInRange() {
        assertThat(IpLiteral.isCidr("10.8.0.0/24")).isTrue();
        assertThat(IpLiteral.isCidr("0.0.0.0/0")).isTrue();
        assertThat(IpLiteral.isCidr("fd11::/64")).isTrue();
        assertThat(IpLiteral.isCidr("10.8.0.0/33")).isFalse();
        assertThat(IpLiteral.isCidr("fd11::/129")).isFalse();
        assertThat(IpLiteral.isCidr("10.8.0.0")).isFalse();
        assertThat(IpLiteral.isCidr("10.8.0.0/")).isFalse();
        assertThat(IpLiteral.isCidr("10.8.0.0/24 accept")).isFalse();
        assertThat(IpLiteral.isCidr("host.example/24")).isFalse();
        assertThat(IpLiteral.isCidr("10.8.0.0/2/4")).isFalse();
    }
}
