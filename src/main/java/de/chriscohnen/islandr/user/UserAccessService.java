package de.chriscohnen.islandr.user;

import de.chriscohnen.islandr.auth.SessionService;
import de.chriscohnen.islandr.firewall.RulesetService;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.peer.PeerService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.util.List;

/**
 * Withdrawing a user's network access, in one place.
 *
 * <p>Disabling a user used to block only their portal/OIDC login while their
 * already-configured WireGuard peers kept working — surprising for anyone
 * locking an account, since "disabled" should mean no network either. The
 * cascade that fixed it lived inline in {@code UserResource}, which made it a
 * rule of the admin REST layer rather than of the domain: three call sites
 * ended up disabling a user's peers, and they had already drifted — two
 * recomputed the ruleset afterwards, the manual one did not.
 *
 * <p>A copied access rule is what issue #83 cost in 0.22.0, where a second copy
 * of the grant SQL had silently stopped seeing the automatic "Everyone" role.
 * This class exists so the next caller — the external API's deprovisioning
 * endpoint — extends a rule instead of reproducing it.
 */
@ApplicationScoped
public class UserAccessService {

    @Inject PeerService peers;
    @Inject RulesetService rulesets;
    @Inject SessionService sessions;

    /**
     * Disables every peer of {@code userId} that is still up and returns how
     * many were actually switched off.
     *
     * <p>Only live peers count: re-running over a user whose devices are
     * already down reports zero and changes nothing, so a caller can audit on
     * the return value without logging the same withdrawal on every tick.
     *
     * <p>The user's sessions end with it. {@code SessionFilter} already ignores
     * them while access is withdrawn, but a session left valid would work again
     * as soon as the account is unlocked, without a new sign-in.
     *
     * <p>Deliberately one-way. Re-enabling a user does <b>not</b> bring their
     * peers back: some may have been off for unrelated reasons long before the
     * account was locked, and deciding that a device may reconnect stays an
     * explicit admin action — one by one, or by choosing from the list the
     * enable dialog shows ({@link #restorePeerAccess}).
     *
     * <p>The ruleset is recomputed when something changed. Removing the peer
     * from the interface already stops it connecting, so a stale forward rule
     * grants nothing on its own — but leaving the generated ruleset describing
     * peers that are gone is drift, and drift is what makes the next defect
     * hard to see.
     */
    @Transactional
    public int withdrawPeerAccess(String userId) {
        sessions.revokeAllForUser(userId, null);
        List<Peer> live = Peer.list("userId = ?1 and enabled = true", userId);
        if (live.isEmpty()) return 0;
        for (Peer p : live) peers.setEnabled(p.id, false);
        rulesets.recomputeFromHook();
        return live.size();
    }

    /**
     * Deletes every device of {@code userId}, off the interface first, and returns their names.
     * To be called before the user row goes (BR-044): the foreign key would remove the peer rows
     * as well, but without {@code wg.removePeer}, and with the rows the keys are forgotten. A
     * removal that fails now is remembered and retried, so an unreachable proxy does not stop
     * the user from being deleted.
     */
    @Transactional
    public List<String> deleteDevices(String userId) {
        List<Peer> all = Peer.list("userId", userId);
        List<String> names = all.stream().map(p -> p.name).toList();
        for (Peer p : all) peers.delete(p.id);
        return names;
    }

    /**
     * Switches the chosen peers of {@code userId} back on and returns the ones that were
     * actually off. The admin picks them: the cascade above cannot tell a peer it switched
     * off from one that was off already, so nothing is restored on its own.
     *
     * <p>Ids that are not this user's peers are ignored, so a stale dialog or a forged id
     * cannot enable somebody else's device.
     */
    @Transactional
    public List<Peer> restorePeerAccess(String userId, List<String> peerIds) {
        if (peerIds == null || peerIds.isEmpty()) return List.of();
        List<Peer> off = Peer.list("userId = ?1 and enabled = false and id in ?2", userId, peerIds);
        for (Peer p : off) peers.setEnabled(p.id, true);
        if (!off.isEmpty()) rulesets.recomputeFromHook();
        return off;
    }
}
