package de.chriscohnen.islandr.settings;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubnetSuggesterTest {

    @Test
    void supernets_wideIsThePrivateBlock_narrowIsTheTightestAroundTheNetworks() {
        var s = SubnetSuggester.supernets(List.of("10.77.140.0/24", "10.81.1.0/24", "10.82.1.0/24"));
        assertEquals("10.0.0.0/8", s.wide());
        assertEquals("10.64.0.0/11", s.narrow());
    }

    @Test
    void supernets_partnerNetworksAndIpv6AreIgnored() {
        var s = SubnetSuggester.supernets(List.of("200.1.1.0/24", "fd11::/64", "10.77.140.0/24"));
        assertEquals("10.0.0.0/8", s.wide());
    }

    @Test
    void supernets_noInternalNetwork_suggestsNothing() {
        var s = SubnetSuggester.supernets(List.of("200.1.1.0/24"));
        assertNull(s.wide());
        assertNull(s.narrow());
    }

    @Test
    void supernets_theBlockWithMostNetworksWins() {
        var s = SubnetSuggester.supernets(List.of("192.168.5.0/24", "10.1.0.0/24", "10.2.0.0/24"));
        assertEquals("10.0.0.0/8", s.wide());
    }

    @Test
    void supernets_narrowIsLeftOutWhenItEqualsWide() {
        var s = SubnetSuggester.supernets(List.of("192.168.5.0/24", "192.168.9.0/24"));
        assertEquals("192.168.0.0/16", s.wide());
        assertNull(s.narrow());
    }

    @Test
    void randomSubnet_hasTheSizeAndStaysInside10() {
        for (int prefix : new int[]{24, 22, 20, 18}) {
            String cidr = SubnetSuggester.randomSubnet(prefix, List.of(), 7).orElseThrow();
            assertTrue(cidr.startsWith("10."), cidr);
            assertTrue(cidr.endsWith("/" + prefix), cidr);
        }
    }

    @Test
    void randomSubnet_differsBySeed_andRepeatsForTheSameSeed() {
        assertEquals(SubnetSuggester.randomSubnet(24, List.of(), 1), SubnetSuggester.randomSubnet(24, List.of(), 1));
        assertNotEquals(SubnetSuggester.randomSubnet(24, List.of(), 1), SubnetSuggester.randomSubnet(24, List.of(), 2));
    }

    @Test
    void randomSubnet_avoidsTakenNetworksAndTheDefaultRanges() {
        for (long seed = 0; seed < 300; seed++) {
            String cidr = SubnetSuggester.randomSubnet(18, List.of("10.77.0.0/16"), seed).orElseThrow();
            assertTrue(!cidr.startsWith("10.77."), cidr);
            for (String common : new String[]{"10.0.", "10.1.", "10.8.", "10.10.", "10.100.", "10.255."}) {
                assertTrue(!cidr.startsWith(common), cidr);
            }
        }
    }

    @Test
    void capacity_leavesOutNetworkBroadcastAndTheHub() {
        assertEquals(253, SubnetSuggester.capacity(24));
        assertEquals(16381, SubnetSuggester.capacity(18));
    }

    @Test
    void hubAddress_isTheFirstHostWithThePrefix() {
        assertEquals("10.44.8.1/22", SubnetSuggester.hubAddress("10.44.8.0/22"));
    }
}
