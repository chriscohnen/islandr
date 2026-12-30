package de.chriscohnen.islandr.peer;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link AllowedIpsCalculator}. Plain JUnit — no Quarkus boot needed.
 */
class AllowedIpsCalculatorTest {

    @Test
    void full_ipv4Only_returnsDefaultRoute() {
        String result = AllowedIpsCalculator.compute(
                "FULL", "AUTO", null,
                "10.8.0.0/24", null, null, null,
                null, false);
        assertThat(result).isEqualTo("0.0.0.0/0");
    }

    @Test
    void full_dualStack_includesIpv6DefaultRoute() {
        String result = AllowedIpsCalculator.compute(
                "FULL", "AUTO", null,
                "10.8.0.0/24", "fd11::/64", null, null,
                null, false);
        assertThat(result).isEqualTo("0.0.0.0/0, ::/0");
    }

    @Test
    void split_noSupernet_routesOnlyVpnSubnet() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, null, null,
                null, false);
        assertThat(result).isEqualTo("10.8.0.0/24");
    }

    @Test
    void split_withSupernet_replacesTheVpnSubnetItCovers() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, "10.0.0.0/8", null,
                null, false);
        assertThat(result).isEqualTo("10.0.0.0/8");
    }

    @Test
    void split_supernetNotCoveringTheVpnSubnet_keepsBoth() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "192.168.77.0/24", null, "10.0.0.0/8", null,
                null, false);
        assertThat(result).isEqualTo("192.168.77.0/24, 10.0.0.0/8");
    }

    @Test
    void split_vpnSubnetGivenAsHubAddress_isStillRecognisedAsCovered() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.77.140.1/24", null, "10.0.0.0/8", null,
                null, false);
        assertThat(result).isEqualTo("10.0.0.0/8");
    }

    @Test
    void split_dualStackWithSupernet_listsV6ThenSupernet_theCoveredV4SubnetLeftOut() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", "fd11::/64", "10.0.0.0/8", null,
                null, false);
        assertThat(result).isEqualTo("fd11::/64, 10.0.0.0/8");
    }

    @Test
    void split_dnsInsideRoutedRange_noExtraRouteAppended() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, null, null,
                "10.8.0.1", true);
        assertThat(result).isEqualTo("10.8.0.0/24");
    }

    @Test
    void split_dnsOutsideRoutedRange_appendsHostRoute() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, null, null,
                "10.0.5.1", true);
        assertThat(result).isEqualTo("10.8.0.0/24, 10.0.5.1/32");
    }

    @Test
    void split_dnsOutsideRange_notIncluded_noRouteAppended() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, null, null,
                "10.0.5.1", false);
        assertThat(result).isEqualTo("10.8.0.0/24");
    }

    @Test
    void split_dnsSplitDnsSyntax_domainSuffixIgnored_ipStillRouted() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, null, null,
                "10.0.5.1, ~example.com", true);
        assertThat(result).isEqualTo("10.8.0.0/24, 10.0.5.1/32");
    }

    @Test
    void split_dnsIpv6OutsideRange_appendsSlash128HostRoute() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", "fd11::/64", null, null,
                "fd22::1", true);
        assertThat(result).isEqualTo("10.8.0.0/24, fd11::/64, fd22::1/128");
    }

    @Test
    void full_dnsFixup_neverApplied_defaultRouteAlreadyCoversEverything() {
        String result = AllowedIpsCalculator.compute(
                "FULL", "AUTO", null,
                "10.8.0.0/24", null, null, null,
                "10.0.5.1", true);
        assertThat(result).isEqualTo("0.0.0.0/0");
    }

    @Test
    void manualMode_returnsRawValueVerbatim_ignoresEverythingElse() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "MANUAL", "192.168.99.0/24, ~weird syntax",
                "10.8.0.0/24", "fd11::/64", "10.0.0.0/8", List.of("192.168.50.0/24"),
                "10.0.5.1", true);
        assertThat(result).isEqualTo("192.168.99.0/24, ~weird syntax");
    }

    // ── site CIDRs vs. supernet coverage (issue #33 follow-up) ──────────────

    @Test
    void split_noSupernet_listsEverySiteCidrIndividually() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, null, List.of("10.20.0.0/16", "192.168.1.0/24"),
                null, false);
        assertThat(result).isEqualTo("10.8.0.0/24, 10.20.0.0/16, 192.168.1.0/24");
    }

    @Test
    void split_siteCidrInsideSupernet_omittedAsRedundant() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, "10.0.0.0/8", List.of("10.20.0.0/16"),
                null, false);
        assertThat(result).isEqualTo("10.0.0.0/8");
    }

    @Test
    void split_siteCidrOutsideSupernet_stillListedIndividually() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, "10.0.0.0/8", List.of("192.168.1.0/24"),
                null, false);
        assertThat(result).isEqualTo("10.0.0.0/8, 192.168.1.0/24");
    }

    @Test
    void split_mixOfCoveredAndUncoveredSites_onlyUncoveredListed() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, "10.0.0.0/8",
                List.of("10.20.0.0/16", "192.168.1.0/24", "172.16.5.0/24"),
                null, false);
        assertThat(result).isEqualTo("10.0.0.0/8, 192.168.1.0/24, 172.16.5.0/24");
    }

    @Test
    void full_ignoresSiteCidrs_defaultRouteAlreadyCoversEverything() {
        String result = AllowedIpsCalculator.compute(
                "FULL", "AUTO", null,
                "10.8.0.0/24", null, null, List.of("192.168.1.0/24"),
                null, false);
        assertThat(result).isEqualTo("0.0.0.0/0");
    }

    @Test
    void split_malformedSupernet_failsSafeByListingAllSites() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, "not-a-cidr", List.of("10.20.0.0/16"),
                null, false);
        assertThat(result).isEqualTo("10.8.0.0/24, not-a-cidr, 10.20.0.0/16");
    }

    @Test
    void split_emptySiteCidrList_noChangeFromSupernetOnly() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null,
                "10.8.0.0/24", null, "10.0.0.0/8", List.of(),
                null, false);
        assertThat(result).isEqualTo("10.0.0.0/8");
    }

    // BR-050 (#86): nothing is routed into the tunnel in a family it, or the device, does not carry.

    @Test
    void split_hubWithoutIpv4_listsNoIpv4Network() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null, null, "fd11::/64", "10.0.0.0/8",
                List.of("10.20.0.0/16", "fd20::/64", "192.168.1.0/24"), "fd11::1, 1.1.1.1, 2606:4700::1111", true);
        assertThat(result).isEqualTo("fd11::/64, fd20::/64, 2606:4700::1111/128");
    }

    @Test
    void split_hubWithoutIpv4_anIpv6SupernetWorksAsBefore() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null, "", "fd11::/64", "fd20::/16",
                List.of("fd20:1::/64", "10.20.0.0/16"), null, true);
        assertThat(result).isEqualTo("fd11::/64, fd20::/16");
    }

    @Test
    void full_hubWithoutIpv4_isTheIpv6DefaultRoute() {
        assertThat(AllowedIpsCalculator.compute("FULL", "AUTO", null, null, "fd11::/64", null, List.of(), null, true))
                .isEqualTo("::/0");
    }

    @Test
    void split_deviceWithoutIpv4_onAHubWithBoth_listsNoIpv4Network() {
        String result = AllowedIpsCalculator.compute(
                "SPLIT", "AUTO", null, "10.8.0.0/24", "fd11::/64", "10.0.0.0/8",
                List.of("192.168.1.0/24", "fd20::/64"), "fd11::1, 1.1.1.1", true, false);
        assertThat(result).isEqualTo("fd11::/64, fd20::/64");
    }

    /** A full tunnel promises that nothing goes past it, so it keeps the route it cannot serve. */
    @Test
    void full_deviceWithoutIpv4_onAHubWithBoth_stillLetsNoIpv4Past() {
        assertThat(AllowedIpsCalculator.compute(
                "FULL", "AUTO", null, "10.8.0.0/24", "fd11::/64", null, List.of(), null, true, false))
                .isEqualTo("0.0.0.0/0, ::/0");
    }

    @Test
    void manual_staysWhatTheAdminTyped_withoutIpv4Too() {
        assertThat(AllowedIpsCalculator.compute(
                "SPLIT", "MANUAL", "10.8.0.0/24", null, "fd11::/64", null, List.of(), null, true, false))
                .isEqualTo("10.8.0.0/24");
    }
}
