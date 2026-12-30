package de.chriscohnen.islandr.settings;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The DNS line of a client config: the hub's resolver first, never twice. */
class EffectiveClientDnsTest {

    private static Settings settings(boolean resolver, String clientDns) {
        Settings s = new Settings();
        s.wgSubnet = "10.197.136.0/24";
        s.dnsResolverEnabled = resolver;
        s.wgClientDns = clientDns;
        return s;
    }

    @Test
    void resolverOff_isTheFieldVerbatim() {
        assertThat(settings(false, "1.1.1.1").effectiveClientDns()).isEqualTo("1.1.1.1");
    }

    @Test
    void resolverOn_putsTheHubFirst_beforeWhatTheAdminTyped() {
        assertThat(settings(true, "1.1.1.1").effectiveClientDns()).isEqualTo("10.197.136.1, 1.1.1.1");
        assertThat(settings(true, null).effectiveClientDns()).isEqualTo("10.197.136.1");
    }

    @Test
    void hubAddressAlreadyInTheField_isNotAddedAgain() {
        assertThat(settings(true, "10.197.136.1, lab.example.de").effectiveClientDns())
                .isEqualTo("10.197.136.1, lab.example.de");
        assertThat(settings(true, "1.1.1.1 10.197.136.1").effectiveClientDns())
                .isEqualTo("1.1.1.1 10.197.136.1");
        // a longer address that merely starts with the hub's is not the hub
        assertThat(settings(true, "10.197.136.10").effectiveClientDns()).isEqualTo("10.197.136.1, 10.197.136.10");
    }

    // BR-050: the line has to name an address the device can reach.

    private static Settings both(String clientDns) {
        Settings s = settings(true, clientDns);
        s.wgSubnet6 = "fd11:5ee::/64";
        return s;
    }

    @Test
    void aDeviceWithoutIpv4_isGivenTheHubsIpv6Address() {
        assertThat(both(null).effectiveClientDns(false, true)).isEqualTo("fd11:5ee::1");
        assertThat(both("1.1.1.1").effectiveClientDns(false, true)).isEqualTo("fd11:5ee::1, 1.1.1.1");
    }

    @Test
    void theHubsIpv4AddressTypedIntoTheField_isReplacedForIt_notLeftBeside() {
        assertThat(both("10.197.136.1, lab.example.de").effectiveClientDns(false, true))
                .isEqualTo("fd11:5ee::1, lab.example.de");
        assertThat(both("10.197.136.1 FD11:5EE:0::1").effectiveClientDns(false, true)).isEqualTo("fd11:5ee::1");
        assertThat(both("10.197.136.10").effectiveClientDns(false, true)).isEqualTo("fd11:5ee::1, 10.197.136.10");
    }

    @Test
    void aDeviceWithIpv4_keepsTheLineItAlwaysHad() {
        assertThat(both("1.1.1.1").effectiveClientDns(true, true)).isEqualTo("10.197.136.1, 1.1.1.1");
        assertThat(both("1.1.1.1").effectiveClientDns(true, false)).isEqualTo("10.197.136.1, 1.1.1.1");
        assertThat(both("1.1.1.1").effectiveClientDns()).isEqualTo("10.197.136.1, 1.1.1.1");
    }

    @Test
    void onAHubWithoutIpv4_theHubsIpv6AddressIsTheOnlyOne() {
        Settings s = both(null);
        s.wgSubnet = null;
        assertThat(s.effectiveClientDns()).isEqualTo("fd11:5ee::1");
        assertThat(s.effectiveClientDns(true, true)).as("an IPv4 address left over from before").isEqualTo("fd11:5ee::1");
        assertThat(s.effectiveClientDns(false, true)).isEqualTo("fd11:5ee::1");
    }

    @Test
    void resolverOff_isTheFieldVerbatim_forADeviceWithoutIpv4Too() {
        Settings s = both("10.197.136.1");
        s.dnsResolverEnabled = false;
        assertThat(s.effectiveClientDns(false, true)).isEqualTo("10.197.136.1");
    }
}
