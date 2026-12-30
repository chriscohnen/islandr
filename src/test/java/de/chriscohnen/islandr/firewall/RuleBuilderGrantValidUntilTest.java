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

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * rev-check-grant-validuntil (F13): expiry used to hang on the 60-second job alone. A render
 * between ticks, or after a failed tick, handed an expired direct grant out again.
 */
@QuarkusTest
class RuleBuilderGrantValidUntilTest {

    @Inject RuleBuilder builder;
    @Inject EntityManager em;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);

    @AfterEach
    @Transactional
    void cleanup() {
        em.createNativeQuery("DELETE FROM user_resource_grant_ports").executeUpdate();
        UserResourceGrant.delete("resourceId in (select id from Resource where name like ?1)", "VU-%" + suffix);
        Peer.delete("name like ?1", "vu-%" + suffix);
        ResourcePort.delete("resourceId in (select id from Resource where name like ?1)", "VU-%" + suffix);
        Resource.delete("name like ?1", "VU-%" + suffix);
        Site.delete("name like ?1", "VU-Site-" + suffix);
        User.delete("email like ?1", "vu-%" + suffix + "@example.test");
    }

    @Transactional
    void fixture(Instant validUntil) {
        Site site = Site.createNew("VU-Site-" + suffix, "10.93.0.0/24", null);
        site.persist();
        Resource res = Resource.createNew(site.id, "VU-Res-" + suffix, "10.93.0.10", null, "computer");
        res.persist();
        ResourcePort.createNew(res.id, 22, null, "tcp", "SSH", null, null, false, false, "native").persist();
        User u = User.createNew("VU User " + suffix, "vu-u-" + suffix + "@example.test");
        u.persist();
        UserResourceGrant g = UserResourceGrant.createNew(u.id, res.id, true);
        g.validUntil = validUntil;
        g.persist();
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        Peer.createNew(u.id, "vu-peer-" + suffix, Base64.getEncoder().encodeToString(key), "10.8.9.41").persist();
    }

    @Transactional
    String ruleset() {
        return RulesetTexts.withoutMarks(builder.build().rulesetText());
    }

    private static final String RULE = "10.93.0.10 tcp dport 22 accept";

    @Test
    void anExpiredDirectGrant_rendersNoRule_beforeTheJobHasRemovedIt() {
        fixture(Instant.now().minus(1, ChronoUnit.MINUTES));
        assertThat(ruleset()).doesNotContain(RULE);
    }

    @Test
    void aFutureDirectGrant_stillRenders() {
        fixture(Instant.now().plus(1, ChronoUnit.HOURS));
        assertThat(ruleset()).contains(RULE);
    }

    @Test
    void aPermanentDirectGrant_stillRenders() {
        fixture(null);
        assertThat(ruleset()).contains(RULE);
    }
}
