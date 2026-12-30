package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.firewall.MockNftablesAdapter;
import de.chriscohnen.islandr.firewall.NftablesAdapter;
import de.chriscohnen.islandr.firewall.RulesetService;
import de.chriscohnen.islandr.user.User;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * rev-selfshare-expiry: a self-share past its {@code validUntil} must leave the ruleset when it
 * lapses, not at the next unrelated change. {@code RuleBuilder} only checks the deadline while
 * it builds; nothing rebuilt when the deadline passed.
 */
@QuarkusTest
class PeerSelfShareExpiryJobTest {

    @Inject PeerSelfShareExpiryJob job;
    @Inject RulesetService rulesets;
    @Inject NftablesAdapter nftAdapter;

    private final List<String> userIds = new ArrayList<>();

    private MockNftablesAdapter nft() {
        return (MockNftablesAdapter) ClientProxy.unwrap(nftAdapter);
    }

    @AfterEach
    void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            de.chriscohnen.islandr.settings.Settings.<de.chriscohnen.islandr.settings.Settings>findById(de.chriscohnen.islandr.settings.Settings.SINGLETON_ID).peerSelfShareEnabled = false;
            for (String id : userIds) {
                Peer.delete("userId", id); // cascades peer_self_shares
                User.deleteById(id);
            }
        });
        userIds.clear();
        QuarkusTransaction.requiringNew().run(() -> rulesets.recomputeFromHook());
    }

    private record Seed(String shareId, String tag) {}

    /** Owner and colleague each with an enabled device, one share from the owner to the colleague. */
    private Seed seedShare(Instant validUntil) {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        return QuarkusTransaction.requiringNew().call(() -> {
            de.chriscohnen.islandr.settings.Settings.<de.chriscohnen.islandr.settings.Settings>findById(de.chriscohnen.islandr.settings.Settings.SINGLETON_ID).peerSelfShareEnabled = true;
            User owner = User.createNew("Owner " + tag, "owner-" + tag + "@example.test");
            owner.persist();
            User colleague = User.createNew("Colleague " + tag, "colleague-" + tag + "@example.test");
            colleague.persist();
            userIds.add(owner.id);
            userIds.add(colleague.id);
            Peer ownerPeer = peer(owner.id, "own-" + tag);
            peer(colleague.id, "col-" + tag);
            PeerSelfShare s = PeerSelfShare.createNew(ownerPeer.id, colleague.id, 4455, validUntil);
            s.persist();
            return new Seed(s.id, tag);
        });
    }

    private static Peer peer(String userId, String name) {
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        Peer p = Peer.createNew(userId, name, java.util.Base64.getEncoder().encodeToString(key), TestPeerIps.next());
        p.persist();
        return p;
    }

    private boolean ruleLive(String tag) {
        String applied = nft().lastApplied;
        return applied != null && applied.contains("islandr:self-share") && applied.contains("owner=own-" + tag);
    }

    @Test
    void aShareThatLapsedSinceTheLastTickLeavesTheRuleset() {
        Seed seed = seedShare(Instant.now().plusSeconds(3600));
        QuarkusTransaction.requiringNew().run(() -> rulesets.recomputeFromHook());
        assertThat(ruleLive(seed.tag())).as("a live share is in the ruleset").isTrue();

        QuarkusTransaction.requiringNew().run(() ->
                PeerSelfShare.<PeerSelfShare>findById(seed.shareId()).validUntil = Instant.now().minusSeconds(10));
        job.windowStartsAt(Instant.now().minusSeconds(60));
        QuarkusTransaction.requiringNew().run(() -> job.expireDue(Instant.now()));

        assertThat(ruleLive(seed.tag())).as("expired, so no rule").isFalse();
    }

    @Test
    void nothingIsRebuiltWhenNoShareLapsed() {
        seedShare(Instant.now().plusSeconds(3600));
        QuarkusTransaction.requiringNew().run(() -> rulesets.recomputeFromHook());
        int before = nft().applyCount;

        job.windowStartsAt(Instant.now().minusSeconds(60));
        QuarkusTransaction.requiringNew().run(() -> job.expireDue(Instant.now()));

        assertThat(nft().applyCount).isEqualTo(before);
    }

    @Test
    void aShareThatLapsedBeforeTheLastTickDoesNotRebuildAgain() {
        seedShare(Instant.now().minusSeconds(600));
        job.windowStartsAt(Instant.now().minusSeconds(60));
        QuarkusTransaction.requiringNew().run(() -> rulesets.recomputeFromHook());
        int before = nft().applyCount;

        QuarkusTransaction.requiringNew().run(() -> job.expireDue(Instant.now()));

        assertThat(nft().applyCount).isEqualTo(before);
    }

    @Test
    void aRevokedShareIsNotCountedAsLapsing() {
        Seed seed = seedShare(Instant.now().minusSeconds(10));
        QuarkusTransaction.requiringNew().run(() ->
                PeerSelfShare.<PeerSelfShare>findById(seed.shareId()).revokedAt = Instant.now().minusSeconds(100));
        QuarkusTransaction.requiringNew().run(() -> rulesets.recomputeFromHook());
        int before = nft().applyCount;

        job.windowStartsAt(Instant.now().minusSeconds(60));
        QuarkusTransaction.requiringNew().run(() -> job.expireDue(Instant.now()));

        assertThat(nft().applyCount).isEqualTo(before);
    }
}
