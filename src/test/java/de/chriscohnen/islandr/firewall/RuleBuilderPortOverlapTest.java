package de.chriscohnen.islandr.firewall;

import de.chriscohnen.islandr.acl.Resource;
import de.chriscohnen.islandr.acl.ResourcePort;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.acl.UserResourceGrant;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.user.User;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * rev-check-port-overlap (F6): the reservation gate and RDP "web-only" filter port <em>rows</em>.
 * A wider row on the same resource ("all ports", a range) used to open the protected port anyway.
 * The ruleset now carries a narrow drop ahead of the accept for every covered protected port.
 */
@QuarkusTest
class RuleBuilderPortOverlapTest {

    @Inject RuleBuilder builder;
    @Inject EntityManager em;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);

    @AfterEach
    @Transactional
    void cleanup() {
        em.createNativeQuery("DELETE FROM resource_reservations").executeUpdate();
        em.createNativeQuery("DELETE FROM user_resource_grant_ports").executeUpdate();
        UserResourceGrant.delete("resourceId in (select id from Resource where name like ?1)", "OVL-%" + suffix);
        Peer.delete("name like ?1", "ovl-%" + suffix);
        ResourcePort.delete("resourceId in (select id from Resource where name like ?1)", "OVL-%" + suffix);
        Resource.delete("name like ?1", "OVL-%" + suffix);
        Site.delete("name like ?1", "OVL-Site-" + suffix);
        User.delete("email like ?1", "ovl-%" + suffix + "@example.test");
    }

    /** A resource granted in full, with the protected RDP row and one wider row. */
    @Transactional
    void fixture(boolean webOnly, Integer capacity, int widePort, Integer wideEnd) {
        Site site = Site.createNew("OVL-Site-" + suffix, "10.92.0.0/24", null);
        site.persist();
        Resource res = Resource.createNew(site.id, "OVL-Res-" + suffix, "10.92.0.10", null, "computer");
        res.persist();
        ResourcePort rdp = ResourcePort.createNew(res.id, 3389, null, "tcp", "RDP", null,
                null, false, false, webOnly ? "web-only" : "native");
        rdp.maxConcurrentUsers = capacity;
        rdp.persist();
        ResourcePort.createNew(res.id, widePort, wideEnd, "tcp", "TCP", null,
                null, false, false, "native").persist();
        User u = User.createNew("OVL User " + suffix, "ovl-u-" + suffix + "@example.test");
        u.persist();
        UserResourceGrant.createNew(u.id, res.id, true).persist();
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        Peer.createNew(u.id, "ovl-peer-" + suffix, Base64.getEncoder().encodeToString(key), "10.8.9.31").persist();
    }

    @Transactional
    String ruleset() {
        return RulesetTexts.withoutMarks(builder.build().rulesetText());
    }

    private static final String DROP = "10.92.0.10 tcp dport 3389 drop";

    @Test
    void allPortsRow_doesNotOpenAnUnheldReservationPort() {
        fixture(false, 1, 0, null);
        String text = ruleset();
        assertThat(text).contains(DROP);
        assertThat(text.indexOf(DROP)).as("the drop sits ahead of the accept-all rule")
                .isLessThan(text.indexOf("10.92.0.10 meta l4proto tcp accept"));
    }

    @Test
    void rangeRowCoveringTheGatedPort_getsADrop() {
        fixture(false, 1, 3000, 4000);
        assertThat(ruleset()).contains(DROP);
    }

    @Test
    void rangeRowNotCoveringTheGatedPort_getsNoDrop() {
        fixture(false, 1, 4000, 4100);
        assertThat(ruleset()).doesNotContain(DROP);
    }

    @Test
    void webOnlyRdpPort_isNotOpenedByAnAllPortsRow() {
        fixture(true, null, 0, null);
        assertThat(ruleset()).contains(DROP);
    }

    @Test
    void anUnprotectedPort_neverGetsADrop() {
        fixture(false, null, 0, null);
        assertThat(ruleset()).doesNotContain(DROP);
    }
}
