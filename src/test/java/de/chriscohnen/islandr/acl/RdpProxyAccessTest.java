package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.auth.Session;
import de.chriscohnen.islandr.auth.SessionFilter;
import de.chriscohnen.islandr.auth.SessionService;
import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.websockets.next.BasicWebSocketConnector;
import io.quarkus.websockets.next.WebSocketClientConnection;
import io.vertx.core.buffer.Buffer;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Who the browser-RDP WebSocket lets in, and who it lets stay. JAX-RS filters do
 * not run on a WebSocket upgrade, so {@link SessionFilter} does not protect this
 * endpoint. A sign-in is valid for up to twelve hours, a user's access may end
 * sooner, and an open connection must not outlive it either.
 *
 * <p>The tests speak to the endpoint over a real WebSocket. The ones about a
 * running connection relay to {@link FakeRdpServer}, so they see both ends go.
 */
@QuarkusTest
class RdpProxyAccessTest {

    @Inject SessionService sessions;
    @Inject SettingsService settings;
    @Inject RdpProxyEndpoint proxy;
    @Inject EntityManager em;
    @TestHTTPResource("/") URI baseUri;

    private FakeRdpServer server;
    private String portId;
    private String resourceId;
    private String siteId;
    private String userId;
    private String adminId;

    @BeforeEach
    void seed() throws Exception {
        server = FakeRdpServer.start();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        QuarkusTransaction.requiringNew().run(() -> {
            settings.get().ironRdpEnabled = true;
            User user = User.createNew("Rdp " + suffix, "rdp-" + suffix + "@firma.de");
            user.persist();
            userId = user.id;
            User admin = User.createNew("RdpAdmin " + suffix, "rdpadmin-" + suffix + "@firma.de");
            admin.isAdmin = true;
            admin.persist();
            adminId = admin.id;
            Site site = Site.createNew("RdpSite-" + suffix, "10.67.0.0/16", null);
            site.persist();
            siteId = site.id;
            Resource res = Resource.createNew(site.id, "RdpTerminal-" + suffix, "127.0.0.1", null, "computer");
            res.persist();
            resourceId = res.id;
            ResourcePort port = ResourcePort.createNew(res.id, server.port(), null, "tcp", "RDP", null, null, false, false, "native");
            port.persist();
            portId = port.id;
            UserResourceGrant.createNew(user.id, res.id, true).persist();
        });
    }

    @AfterEach
    void cleanup() throws Exception {
        QuarkusTransaction.requiringNew().run(() -> {
            settings.get().ironRdpEnabled = false;
            Session.delete("userId in ?1", List.of(userId, adminId));
            ResourceReservation.delete("portId", portId);
            em.createNativeQuery("DELETE FROM user_resource_grant_ports WHERE port_id = ?1")
                    .setParameter(1, portId).executeUpdate();
            UserResourceGrant.delete("userId", userId);
            RoleResourceGrant.delete("resourceId", resourceId);
            ResourcePort.deleteById(portId);
            Resource.deleteById(resourceId);
            Site.deleteById(siteId);
            User.deleteById(userId);
            User.deleteById(adminId);
        });
        server.close();
    }

    // -- opening a connection -------------------------------------------------

    @Test
    void aUserWithAGrantGetsThrough() throws Exception {
        assertThat(isServed(signIn(userId), null)).isTrue();
    }

    @Test
    void aDisabledUserIsRefusedEvenWhileSignedIn() throws Exception {
        String session = signIn(userId);
        changeUser(userId, u -> u.enabled = false);

        assertThat(isServed(session, null)).isFalse();
    }

    @Test
    void aUserWhoseAccessWindowHasClosedIsRefused() throws Exception {
        String session = signIn(userId);
        changeUser(userId, u -> u.validUntil = Instant.now().minusSeconds(1));

        assertThat(isServed(session, null)).isFalse();
    }

    @Test
    void aDeletedUserIsRefusedEvenWhereEveryoneHasAccess() throws Exception {
        grantToEveryone();
        String session = signIn(userId);
        assertThat(isServed(session, null)).isTrue();

        QuarkusTransaction.requiringNew().run(() -> User.deleteById(userId));

        assertThat(isServed(session, null)).isFalse();
    }

    @Test
    void anAdminPreviewsWhatAUserReaches() throws Exception {
        assertThat(isServed(signIn(adminId), userId)).isTrue();
    }

    @Test
    void aDisabledAdminCannotBorrowAnotherUsersAccess() throws Exception {
        String session = signIn(adminId);
        changeUser(adminId, u -> u.enabled = false);

        assertThat(isServed(session, userId)).isFalse();
    }

    @Test
    void someoneWithoutAdminRightsCannotBorrowAnotherUsersAccess() throws Exception {
        assertThat(isServed(signIn(userId), userId)).isFalse();
    }

    /** A preview shows what the user reaches, and a disabled user reaches nothing. */
    @Test
    void previewingADisabledUserReachesNothing() throws Exception {
        changeUser(userId, u -> u.enabled = false);

        assertThat(isServed(signIn(adminId), userId)).isFalse();
    }

    /** The firewall stops counting such a grant at once, not only when the expiry job removes it. */
    @Test
    void aGrantPastItsDeadlineNoLongerCounts() throws Exception {
        changeGrant(g -> g.validUntil = Instant.now().minusSeconds(1));

        assertThat(isServed(signIn(userId), null)).isFalse();
    }

    @Test
    void aGrantBeforeItsDeadlineCounts() throws Exception {
        changeGrant(g -> g.validUntil = Instant.now().plusSeconds(3600));

        assertThat(isServed(signIn(userId), null)).isTrue();
    }

    @Test
    void aDirectGrantForSinglePortsCountsOnlyForThose() throws Exception {
        changeGrant(g -> g.allPorts = false);
        assertThat(isServed(signIn(userId), null)).as("the port is not in the grant").isFalse();

        changeGrant(g -> em.createNativeQuery(
                        "INSERT INTO user_resource_grant_ports (grant_id, port_id) VALUES (?1, ?2)")
                .setParameter(1, g.id).setParameter(2, portId).executeUpdate());
        assertThat(isServed(signIn(userId), null)).as("the port is in the grant").isTrue();
    }

    /** The firewall holds such a port back until the user has a slot, so the browser must too. */
    @Test
    void aCapacityLimitedPortNeedsAReservation() throws Exception {
        limitPortToOneUser();
        reservePortFor(adminId);

        assertThat(isServed(signIn(userId), null)).isFalse();
    }

    @Test
    void theHolderOfTheReservationGetsThrough() throws Exception {
        limitPortToOneUser();
        reservePortFor(userId);

        assertThat(isServed(signIn(userId), null)).isTrue();
    }

    // -- a connection that is already running ----------------------------------

    @Test
    void aRunningConnectionCarriesOnWhileAccessStands() throws Exception {
        try (Running rdp = new Running(signIn(userId), null)) {
            proxy.endWithdrawnConnections();

            rdp.assertRelays();
        }
    }

    @Test
    void disablingTheUserEndsTheRunningConnection() throws Exception {
        try (Running rdp = new Running(signIn(userId), null)) {
            changeUser(userId, u -> u.enabled = false);
            proxy.endWithdrawnConnections();

            rdp.assertEndedOnBothSides();
        }
    }

    @Test
    void removingTheGrantEndsTheRunningConnection() throws Exception {
        try (Running rdp = new Running(signIn(userId), null)) {
            QuarkusTransaction.requiringNew().run(() -> UserResourceGrant.delete("userId", userId));
            proxy.endWithdrawnConnections();

            rdp.assertEndedOnBothSides();
        }
    }

    @Test
    void signingOutEndsTheRunningConnection() throws Exception {
        String session = signIn(userId);
        try (Running rdp = new Running(session, null)) {
            sessions.revoke(session);
            proxy.endWithdrawnConnections();

            rdp.assertEndedOnBothSides();
        }
    }

    @Test
    void theEndOfTheReservationEndsTheRunningConnection() throws Exception {
        limitPortToOneUser();
        reservePortFor(userId);
        try (Running rdp = new Running(signIn(userId), null)) {
            QuarkusTransaction.requiringNew().run(() -> ResourceReservation.delete("portId", portId));
            proxy.endWithdrawnConnections();

            rdp.assertEndedOnBothSides();
        }
    }

    @Test
    void losingAdminRightsEndsARunningPreview() throws Exception {
        try (Running rdp = new Running(signIn(adminId), userId)) {
            changeUser(adminId, u -> u.isAdmin = false);
            proxy.endWithdrawnConnections();

            rdp.assertEndedOnBothSides();
        }
    }

    @Test
    void switchingBrowserRdpOffEndsTheRunningConnection() throws Exception {
        try (Running rdp = new Running(signIn(userId), null)) {
            QuarkusTransaction.requiringNew().run(() -> settings.get().ironRdpEnabled = false);
            proxy.endWithdrawnConnections();

            rdp.assertEndedOnBothSides();
        }
    }

    /** The grant now stands for another machine; the old one is no longer covered by it. */
    @Test
    void movingTheResourceEndsTheConnectionToItsOldAddress() throws Exception {
        try (Running rdp = new Running(signIn(userId), null)) {
            QuarkusTransaction.requiringNew().run(() -> Resource.<Resource>findById(resourceId).ip = "10.67.0.5");
            proxy.endWithdrawnConnections();

            rdp.assertEndedOnBothSides();
        }
    }

    // -- helpers ----------------------------------------------------------------

    private String signIn(String id) {
        return QuarkusTransaction.requiringNew().call(
                () -> sessions.create(Session.MICROSOFT, "rdp-test", id).id);
    }

    private static void changeUser(String id, Consumer<User> change) {
        QuarkusTransaction.requiringNew().run(() -> change.accept(User.findById(id)));
    }

    /** Leaves the "Everyone" role as the only way to the resource; it has no member list a deletion could empty. */
    private void grantToEveryone() {
        QuarkusTransaction.requiringNew().run(() -> {
            UserResourceGrant.delete("userId", userId);
            Role everyone = Role.find("autoAll", true).firstResult();
            RoleResourceGrant.createNew(everyone.id, resourceId, true).persist();
        });
    }

    private void changeGrant(Consumer<UserResourceGrant> change) {
        QuarkusTransaction.requiringNew().run(
                () -> change.accept(UserResourceGrant.findByUserResource(userId, resourceId)));
    }

    private void limitPortToOneUser() {
        QuarkusTransaction.requiringNew().run(
                () -> ResourcePort.<ResourcePort>findById(portId).maxConcurrentUsers = 1);
    }

    private void reservePortFor(String id) {
        QuarkusTransaction.requiringNew().run(() -> {
            ResourceReservation r = ResourceReservation.createPending(id, portId, resourceId, 60, Instant.now());
            r.activate(Instant.now());
            r.persist();
        });
    }

    private BasicWebSocketConnector connector(String session, String previewUserId) {
        // On the event loop, because the default hands every event to a worker of its
        // own: a close can then overtake the message that was sent before it.
        return BasicWebSocketConnector.create()
                .executionModel(BasicWebSocketConnector.ExecutionModel.NON_BLOCKING)
                .baseUri(baseUri)
                .path("/api/v1/rdp/proxy/" + portId + (previewUserId == null ? "" : "?as=" + previewUserId))
                .addHeader("Cookie", SessionFilter.COOKIE_NAME + "=" + session);
    }

    /**
     * Opens the WebSocket and sends something that is no RDCleanPath request.
     * An accepted connection answers with an error PDU before it closes, a
     * refused one closes without a word.
     */
    private boolean isServed(String session, String previewUserId) throws Exception {
        CompletableFuture<Boolean> served = new CompletableFuture<>();
        WebSocketClientConnection conn = connector(session, previewUserId)
                .onBinaryMessage((c, message) -> served.complete(true))
                .onClose((c, reason) -> served.complete(false))
                .connectAndAwait();
        try {
            conn.sendBinaryAndAwait(Buffer.buffer(new byte[]{0}));
        } catch (RuntimeException alreadyClosed) {
            // Refused before the message went out.
        }
        try {
            return served.get(10, TimeUnit.SECONDS);
        } finally {
            if (conn.isOpen()) conn.closeAndAwait();
        }
    }

    /** A connection past the handshake: what the browser sends, the RDP server echoes. */
    private final class Running implements AutoCloseable {
        private final BlockingQueue<byte[]> received = new LinkedBlockingQueue<>();
        private final CompletableFuture<Void> closed = new CompletableFuture<>();
        private final WebSocketClientConnection conn;

        Running(String session, String previewUserId) throws Exception {
            conn = connector(session, previewUserId)
                    .onBinaryMessage((c, message) -> received.add(message.getBytes()))
                    .onClose((c, reason) -> closed.complete(null))
                    .connectAndAwait();
            conn.sendBinaryAndAwait(Buffer.buffer(FakeRdpServer.cleanPathRequest()));
            assertThat(received.poll(10, TimeUnit.SECONDS)).as("RDCleanPath response").isNotNull();
            assertRelays();
        }

        void assertRelays() throws Exception {
            conn.sendBinaryAndAwait(Buffer.buffer("ping"));
            assertThat(received.poll(10, TimeUnit.SECONDS)).asString().isEqualTo("ping");
        }

        void assertEndedOnBothSides() {
            assertThat(closed).as("the browser's side").succeedsWithin(5, TimeUnit.SECONDS);
            assertThat(server.disconnected()).as("the RDP server's side").succeedsWithin(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            if (conn.isOpen()) conn.closeAndAwait();
        }
    }
}
