package de.chriscohnen.islandr.dns;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.PortUnreachableException;
import java.util.Arrays;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;

/**
 * BR-050 (#86): the resolver listens on every tunnel address the hub has. A device without IPv4 has
 * no way to the IPv4 one. Asked over real sockets: 127.0.0.1 and ::1 stand in for the tunnel
 * addresses, because those two exist on every machine.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
@TestProfile(DnsResolverTcpBindFailureTest.Port.class)
class DnsBothFamiliesTest {

    private static final int PORT = DnsResolverTcpBindFailureTest.TEST_PORT;
    private static final String ZONE = "both.test";
    private static final String LOOP4 = "127.0.0.0/24", LOOP6 = "::/126";
    /** Valid, but on no interface of any machine: binding there fails. */
    private static final String NOWHERE4 = "203.0.113.0/24", NOWHERE6 = "2001:db8:49::/64";

    @Inject DnsResolverService resolver;

    private String oldV4, oldV6, oldZone;
    private boolean oldAll;

    @BeforeEach
    void remember() {
        QuarkusTransaction.requiringNew().run(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            oldV4 = s.wgSubnet;
            oldV6 = s.wgSubnet6;
            oldZone = s.dnsResolverZone;
            oldAll = s.dnsResolveAllResourcesAndPeers;
            s.dnsResolverZone = ZONE;
            s.dnsResolveAllResourcesAndPeers = false;
        });
    }

    @AfterEach
    void restore() {
        QuarkusTransaction.requiringNew().run(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            s.dnsResolverEnabled = false;
            s.wgSubnet = oldV4;
            s.wgSubnet6 = oldV6;
            s.dnsResolverZone = oldZone;
            s.dnsResolveAllResourcesAndPeers = oldAll;
            Peer.delete("name like 'both-%'");
        });
        resolver.reconcile();
        assertThat(resolver.isRunning()).isFalse();
    }

    @Test
    void itAnswersOnBothAddresses_overUdpAndTcp() throws Exception {
        listenOn(LOOP4, LOOP6);

        assertThat(resolver.isRunning()).isTrue();
        assertThat(resolver.isTcpRunning()).isTrue();
        for (String hub : new String[] {"127.0.0.1", "::1"}) {
            assertThat(address(udp(hub, "hub." + ZONE, DnsWireFormat.TYPE_A))).as(hub).isEqualTo("127.0.0.1");
            assertThat(address(udp(hub, "hub." + ZONE, DnsWireFormat.TYPE_AAAA))).as(hub).isEqualTo("0:0:0:0:0:0:0:1");
            assertThat(address(tcp(hub, "hub." + ZONE, DnsWireFormat.TYPE_A))).as(hub).isEqualTo("127.0.0.1");
        }
    }

    @Test
    void onAHubWithoutIpv4_itAnswersOnTheIpv6AddressOnly_andTheHubsNameHasNoARecord() throws Exception {
        listenOn(null, LOOP6);

        assertThat(address(udp("::1", "hub." + ZONE, DnsWireFormat.TYPE_AAAA))).isEqualTo("0:0:0:0:0:0:0:1");
        byte[] a = udp("::1", "hub." + ZONE, DnsWireFormat.TYPE_A);
        assertThat(a[3] & 0x0f).as("rcode: the name exists").isZero();
        assertThat(a[7]).as("answers").isZero();
        assertThat(udp("127.0.0.1", "hub." + ZONE, DnsWireFormat.TYPE_A)).as("nobody there").isNull();
        given().when().get("/api/v1/dns/status").then().statusCode(200)
                .body("running", equalTo(true))
                .body("bindAddress", equalTo("::1"))
                .body("listeners.address", contains("::1"));
    }

    /** The interface has no IPv6 address yet, although the settings name a subnet: IPv4 devices must not notice. */
    @Test
    void anAddressTheInterfaceLacks_doesNotTakeTheOtherOneDown_andIsNamed() throws Exception {
        listenOn(LOOP4, NOWHERE6);

        assertThat(resolver.isRunning()).isTrue();
        assertThat(address(udp("127.0.0.1", "hub." + ZONE, DnsWireFormat.TYPE_A))).isEqualTo("127.0.0.1");
        given().when().get("/api/v1/dns/status").then().statusCode(200)
                .body("running", equalTo(true))
                .body("tcpRunning", equalTo(true))
                .body("listeners.address", contains("127.0.0.1", "2001:db8:49::1"))
                .body("listeners.listening", contains(true, false));
    }

    @Test
    void anIpv6SubnetAddedLater_isListenedOnAfterSaving() throws Exception {
        listenOn(LOOP4, null);
        assertThat(udp("::1", "hub." + ZONE, DnsWireFormat.TYPE_A)).isNull();

        listenOn(LOOP4, LOOP6);

        assertThat(address(udp("::1", "hub." + ZONE, DnsWireFormat.TYPE_A))).isEqualTo("127.0.0.1");
        assertThat(address(udp("127.0.0.1", "hub." + ZONE, DnsWireFormat.TYPE_A))).isEqualTo("127.0.0.1");

        listenOn(null, LOOP6);
        assertThat(udp("127.0.0.1", "hub." + ZONE, DnsWireFormat.TYPE_A)).as("the subnet is gone").isNull();
    }

    /** Changing the subnet comes before changing the interface; until then the old address goes on answering. */
    @Test
    void theOldAddressKeepsAnswering_untilTheNewOneWorks() throws Exception {
        listenOn(LOOP4, null);
        listenOn(NOWHERE4, null);
        assertThat(udp("127.0.0.1", "hub." + ZONE, DnsWireFormat.TYPE_A)).isNotNull();

        listenOn(null, LOOP6);
        assertThat(udp("127.0.0.1", "hub." + ZONE, DnsWireFormat.TYPE_A)).isNull();
        assertThat(udp("::1", "hub." + ZONE, DnsWireFormat.TYPE_AAAA)).isNotNull();
    }

    /** Java names the asking address 0:0:0:0:0:0:0:1, the database ::1. Taken for two, the device is
     *  a stranger, and its owner's other devices and resources do not exist for it. */
    @Test
    void aDeviceAskingOverIpv6IsRecognised() throws Exception {
        QuarkusTransaction.requiringNew().run(() -> {
            User u = User.createNew("Both", "both-" + UUID.randomUUID() + "@example.test");
            u.persist();
            peer(u.id, "both-asking", null, "::1");
            peer(u.id, "both-other", null, "fd49::7");
        });
        listenOn(null, LOOP6);

        assertThat(address(udp("::1", "both-other." + ZONE, DnsWireFormat.TYPE_AAAA))).isEqualTo("fd49:0:0:0:0:0:0:7");
        given().contentType("application/json")
                .body("{\"name\":\"both-other." + ZONE + "\",\"sourceIp\":\"0:0:0:0:0:0:0:1\",\"type\":\"AAAA\"}")
                .when().post("/api/v1/dns/lookup").then().statusCode(200).body("result", equalTo("answer"));
    }

    /** Rows from before V115 keep the spelling somebody typed. */
    @Test
    void aDeviceWhoseAddressWasTypedInAnotherSpellingIsRecognisedToo() throws Exception {
        QuarkusTransaction.requiringNew().run(() -> {
            User u = User.createNew("Both", "both-" + UUID.randomUUID() + "@example.test");
            u.persist();
            peer(u.id, "both-asking", null, "0::0:1");
            peer(u.id, "both-other", null, "fd49::7");
        });
        listenOn(null, LOOP6);

        assertThat(address(udp("::1", "both-other." + ZONE, DnsWireFormat.TYPE_AAAA))).isEqualTo("fd49:0:0:0:0:0:0:7");
    }

    // ── helpers ──

    private void listenOn(String v4, String v6) {
        QuarkusTransaction.requiringNew().run(() -> {
            Settings s = Settings.findById(Settings.SINGLETON_ID);
            s.wgSubnet = v4;
            s.wgSubnet6 = v6;
            s.dnsResolverEnabled = true;
        });
        resolver.reconcile();
    }

    private static void peer(String userId, String name, String ip, String ip6) {
        Peer p = Peer.createNew(userId, name, (UUID.randomUUID() + "" + UUID.randomUUID()).replace("-", "").substring(0, 43) + "=", ip);
        p.assignedIpv6 = ip6;
        p.persist();
    }

    /** The answer, or null when nothing listens there. */
    private static byte[] udp(String hub, String name, int type) throws Exception {
        byte[] q = DnsWireFormatTest.rawQuery(7, true, name, type);
        try (DatagramSocket s = new DatagramSocket()) {
            s.setSoTimeout(1500);
            s.connect(InetAddress.getByName(hub), PORT);
            s.send(new DatagramPacket(q, q.length));
            DatagramPacket in = new DatagramPacket(new byte[512], 512);
            s.receive(in);
            return Arrays.copyOf(in.getData(), in.getLength());
        } catch (SocketTimeoutException | PortUnreachableException e) {
            return null;
        }
    }

    private static byte[] tcp(String hub, String name, int type) throws Exception {
        byte[] q = DnsWireFormatTest.rawQuery(7, true, name, type);
        try (Socket s = new Socket(InetAddress.getByName(hub), PORT)) {
            s.setSoTimeout(1500);
            s.getOutputStream().write(new byte[] {(byte) (q.length >> 8), (byte) q.length});
            s.getOutputStream().write(q);
            int len = (s.getInputStream().read() << 8) | s.getInputStream().read();
            return s.getInputStream().readNBytes(len);
        }
    }

    private static String address(byte[] answer) throws Exception {
        assertThat(answer).as("an answer").isNotNull();
        assertThat(answer[7]).as("number of answers").isEqualTo((byte) 1);
        int len = answer[answer.length - 17] == 16 && answer.length > 40 ? 16 : 4;
        return InetAddress.getByAddress(Arrays.copyOfRange(answer, answer.length - len, answer.length)).getHostAddress();
    }
}
