package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.auth.Session;
import de.chriscohnen.islandr.auth.SessionService;
import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.user.User;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.time.Instant;

/**
 * Zero-trust gate for the IronRDP browser proxy.
 *
 * <p>{@link #decide} answers one question in full: may this sign-in reach this
 * port right now. The proxy asks it when a connection opens and keeps asking
 * while the connection runs, so whatever ends access ends the connection too,
 * whether that is the sign-in, the user, the grant, the reservation or the setting.
 *
 * <p>The grant part of the answer is not made here — it is
 * {@link AclResolutionService#hasPortAccess}, the same resolver the nftables
 * ruleset and the self-service portal answer from. This class used to carry a
 * second copy of the grant SQL that joined {@code user_roles} directly and so
 * never saw the automatic "Everyone" role: the firewall let a user through and
 * the browser session refused them (R-171, issue #83). The duplication was the
 * defect; the missing union was only its symptom.
 */
@ApplicationScoped
public class RdpGrantService {

    @Inject AclResolutionService acl;
    @Inject ReservationService reservations;
    @Inject SessionService sessions;
    @Inject SettingsService settings;

    /**
     * What a connection asks for. The proxy keeps it for as long as the
     * connection runs.
     *
     * @param sessionToken  value of the session cookie, null without one
     * @param previewUserId whose access an admin wants to see, null for one's own
     */
    public record AccessRequest(String sessionToken, String portId, String previewUserId) {}

    /**
     * @param target  where to connect, null when refused
     * @param message who gets through, or why nobody does; for the log only
     */
    public record Decision(RdpTarget target, String message) {
        public boolean allowed() { return target != null; }

        private static Decision refuse(String reason) { return new Decision(null, reason); }
    }

    @Transactional
    public Decision decide(AccessRequest request) {
        if (!settings.get().ironRdpEnabled) return Decision.refuse("browser RDP is switched off in Settings");
        Session session = sessions.findActive(request.sessionToken());
        if (session == null) return Decision.refuse("not signed in");

        String requester = session.isLocalAdmin() ? "local admin" : "user " + session.userId;
        String previewUserId = request.previewUserId();
        if (previewUserId == null) {
            return answer(resolveTarget(request.portId(), session.userId, session.isLocalAdmin()),
                    requester, request.portId());
        }
        // A preview shows exactly what the other user reaches, so it runs on that
        // user's access alone, without the local admin's bypass.
        if (!session.isLocalAdmin() && !isActiveAdmin(session.userId)) {
            return Decision.refuse(requester + " asked for a preview without being an admin");
        }
        return answer(resolveTarget(request.portId(), previewUserId, false),
                requester + " previewing user " + previewUserId, request.portId());
    }

    private static Decision answer(RdpTarget target, String who, String portId) {
        return target == null
                ? Decision.refuse("no RDP access for " + who + " on port " + portId)
                : new Decision(target, who);
    }

    /**
     * Returns the TCP target for this user, or {@code null} if the port does not
     * exist, is not RDP, or the user cannot reach it right now.
     *
     * @param localAdmin true when the session belongs to the ENV-bootstrapped admin
     *                   (bypasses ACL check, still requires port to be RDP)
     */
    @Transactional
    public RdpTarget resolveTarget(String portId, String userId, boolean localAdmin) {
        ResourcePort port = ResourcePort.findById(portId);
        if (port == null || !"RDP".equalsIgnoreCase(port.protocol)) return null;

        Resource resource = Resource.findById(port.resourceId);
        if (resource == null) return null;

        if (!localAdmin && !reachesNow(userId, port)) return null;

        return new RdpTarget(resource.ip, port.port, port.rdpClipboard, port.rdpFileTransfer);
    }

    /** The conditions the firewall sets for the same port: an active user, a grant and, on a limited port, a slot. */
    private boolean reachesNow(String userId, ResourcePort port) {
        Instant now = Instant.now();
        if (activeUser(userId, now) == null) return false;
        if (!acl.hasPortAccess(userId, port.resourceId, port.id)) return false;
        return !port.isCapacityLimited()
                || reservations.liveReservations(port.id, now).stream().anyMatch(r -> userId.equals(r.userId));
    }

    private static boolean isActiveAdmin(String userId) {
        User user = activeUser(userId, Instant.now());
        return user != null && user.isAdmin;
    }

    /** The user, unless they are gone, disabled or past their access window. */
    private static User activeUser(String userId, Instant now) {
        User user = userId == null ? null : User.findById(userId);
        return user != null && user.accessAllowedAt(now) ? user : null;
    }

    public record RdpTarget(String host, int port, boolean clipboard, boolean fileTransfer) {
        boolean sameAddressAs(RdpTarget other) { return host.equals(other.host) && port == other.port; }
    }
}
