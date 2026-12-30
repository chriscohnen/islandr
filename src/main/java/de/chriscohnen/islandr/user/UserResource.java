package de.chriscohnen.islandr.user;

import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.auth.Auth;
import de.chriscohnen.islandr.auth.AuthContext;
import de.chriscohnen.islandr.firewall.RulesetService;
import io.quarkus.panache.common.Sort;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.validation.Valid;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import java.util.LinkedHashMap;
import java.util.List;
import java.time.Instant;
import java.util.Map;

@Path("/api/v1/users")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class UserResource {

    @Inject AuditService audit;
    @Inject de.chriscohnen.islandr.acl.DeletionAudit deletions;
    @Inject RulesetService rulesets;
    @Inject UserAccessService access;
    @Inject de.chriscohnen.islandr.webhook.WebhookDispatcher webhooks;
    @Inject UserEvents events;
    @Inject de.chriscohnen.islandr.crypto.PasswordHasher passwordHasher;
    @Inject de.chriscohnen.islandr.auth.SessionService sessions;

    /** Returns the profile of the currently authenticated user. Available to all logged-in users. */
    @GET
    @Path("/me")
    public UserDto.Response me(@Context ContainerRequestContext ctx) {
        AuthContext a = Auth.require(ctx);
        if (a.userId() == null) {
            // Local ENV-admin has no User row — return a synthetic minimal response.
            // The ENV admin has no row and therefore no deadline: never
            // expired, always allowed.
            return new UserDto.Response(null, a.principal(), null, a.principal(),
                    null, true, true, null, 0, null, false, null, false, true, null, null);
        }
        User u = User.findById(a.userId());
        if (u == null) throw new jakarta.ws.rs.NotFoundException("user not found");
        return UserDto.Response.from(u);
    }

    /** Stores the user's explicit language preference. Available to all logged-in users. */
    @PUT
    @Path("/me/locale")
    @Transactional
    public UserDto.Response setMyLocale(@Context ContainerRequestContext ctx, UserDto.LocaleRequest body) {
        AuthContext a = Auth.require(ctx);
        if (a.userId() == null) return me(ctx);  // local admin — no-op
        User u = User.findById(a.userId());
        if (u == null) throw new jakarta.ws.rs.NotFoundException("user not found");
        String newLocale = (body != null && body.locale() != null && !body.locale().isBlank())
                ? body.locale().trim().toLowerCase() : null;
        if (newLocale != null && !newLocale.equals("de") && !newLocale.equals("en")) {
            throw new jakarta.ws.rs.BadRequestException("locale must be 'de' or 'en'");
        }
        u.preferredLocale = newLocale;
        return UserDto.Response.from(u);
    }

    @GET
    public List<UserDto.Response> list(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        return User.<User>listAll(Sort.by("createdAt").descending())
                .stream()
                .map(UserDto.Response::from)
                .toList();
    }

    @GET
    @Path("/{id}")
    public UserDto.Response get(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        Auth.requireAdmin(ctx);
        User u = User.findById(id);
        if (u == null) {
            throw new NotFoundException("user not found: " + id);
        }
        return UserDto.Response.from(u);
    }

    @POST
    @Transactional
    public Response create(@Context ContainerRequestContext ctx, @Valid UserDto.CreateRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        User u = User.createNew(body.name(), body.email());
        u.persist();
        audit.logCreate(a.principal(), "user.create", "User:" + u.name + " (" + u.id + ")",
                Map.of("name", u.name, "email", u.email, "isAdmin", u.isAdmin));
        events.created(u, a.principal(), UserEvents.SOURCE_LOCAL);
        return Response
                .created(UriBuilder.fromResource(UserResource.class).path(u.id).build())
                .entity(UserDto.Response.from(u))
                .build();
    }

    /**
     * Update a user's identity fields: name and email. Email is the local-login
     * username (F-01a) and is globally unique — a collision with another user
     * returns 409. OIDC users are matched by subject, so an email change here is
     * safe (the IdP re-asserts its own email on the next login).
     */
    @PUT
    @Path("/{id}")
    @Transactional
    public UserDto.Response update(@Context ContainerRequestContext ctx,
                                   @PathParam("id") String id,
                                   @Valid UserDto.UpdateRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        User u = User.findById(id);
        if (u == null) throw new NotFoundException("user not found: " + id);
        String name = body.name().strip();
        String email = body.email().strip();
        if (User.count("email = ?1 and id <> ?2", email, id) > 0) {
            throw new WebApplicationException(
                    Response.status(Response.Status.CONFLICT)
                            .entity("email already in use: " + email)
                            .build());
        }
        Map<String, Object> before = Map.of("name", u.name, "email", u.email);
        java.util.List<String> changed = new java.util.ArrayList<>();
        if (!name.equals(u.name)) changed.add("name");
        if (!email.equals(u.email)) changed.add("email");
        u.name = name;
        u.email = email;
        events.updated(u, a.principal(), UserEvents.SOURCE_LOCAL, changed);
        audit.logUpdate(a.principal(), "user.update", "User:" + u.name + " (" + u.id + ")",
                before, Map.of("name", u.name, "email", u.email));
        return UserDto.Response.from(u);
    }

    @PUT
    @Path("/{id}/enabled")
    @Transactional
    public UserDto.Response setEnabled(@Context ContainerRequestContext ctx,
                                       @PathParam("id") String id,
                                       UserDto.EnabledRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        User u = User.findById(id);
        if (u == null) throw new NotFoundException("user not found: " + id);
        if (a.userId() != null && a.userId().equals(id)) {
            throw new jakarta.ws.rs.BadRequestException("cannot disable your own account");
        }
        boolean wanted = body != null && body.enabled();
        if (u.enabled == wanted) return UserDto.Response.from(u);
        u.enabled = wanted;
        String action = wanted ? "user.enable" : "user.disable";
        audit.logUpdate(a.principal(), action, "User:" + u.name + " (" + u.id + ")",
                Map.of("enabled", !wanted), Map.of("enabled", wanted));
        // "Disabled" has to mean no network either, not just no new login —
        // otherwise a locked account keeps tunnelling from devices it already
        // has. The cascade and its one-way rule live in UserAccessService, so
        // every caller that withdraws access applies the same one.
        events.enabledChanged(u, a.principal(), UserEvents.SOURCE_LOCAL);
        if (!wanted) {
            access.withdrawPeerAccess(u.id);
        } else {
            for (de.chriscohnen.islandr.peer.Peer p : access.restorePeerAccess(u.id, body.restorePeerIds())) {
                Map<String, Object> detail = de.chriscohnen.islandr.peer.PeerAudit.detail(p.name, p.assignedIp, p.assignedIpv6);
                detail.put("reason", "user enabled");
                audit.logEvent(a.principal(), "peer.enable", "Peer:" + p.name + " (" + p.id + ")", detail);
                webhooks.publish(de.chriscohnen.islandr.webhook.WebhookEventType.PEER_ENABLED,
                        a.principal(), "Peer:" + p.id, Map.of("peerId", p.id, "name", p.name));
            }
        }
        return UserDto.Response.from(u);
    }

    /**
     * Sets or clears the user's access deadline (issue #53).
     *
     * <p>Extending or clearing a deadline deliberately does not switch the
     * user's peers back on. The expiry job disabled them as an enforcement
     * action, and some may also have been off for unrelated reasons; deciding
     * a device may reconnect stays an explicit, per-peer admin action — the
     * same rule the manual user-disable cascade already follows.
     */
    @PUT
    @Path("/{id}/valid-until")
    @Transactional
    public UserDto.Response setValidUntil(@Context ContainerRequestContext ctx,
                                          @PathParam("id") String id,
                                          UserDto.ValidUntilRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        User u = User.findById(id);
        if (u == null) throw new NotFoundException("user not found: " + id);
        Instant previous = u.validUntil;
        u.validUntil = body == null ? null : body.validUntil();
        audit.logUpdate(a.principal(), "user.set_valid_until", "User:" + u.name + " (" + u.id + ")",
                Map.of("validUntil", previous == null ? "" : previous.toString()),
                Map.of("validUntil", u.validUntil == null ? "" : u.validUntil.toString()));

        // Shortening a deadline into the past is an immediate revocation, not
        // something to leave sitting until the next scheduled tick.
        if (u.isExpiredAt(Instant.now())) {
            access.withdrawPeerAccess(u.id);
        }
        return UserDto.Response.from(u);
    }

    @PUT
    @Path("/{id}/admin")
    @Transactional
    public UserDto.Response setAdmin(@Context ContainerRequestContext ctx,
                                     @PathParam("id") String id,
                                     UserDto.AdminFlagRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        User u = User.findById(id);
        if (u == null) throw new NotFoundException("user not found: " + id);
        boolean wanted = body != null && body.isAdmin();
        if (u.isAdmin == wanted) return UserDto.Response.from(u);  // no-op, no audit
        u.isAdmin = wanted;
        // Two distinct actions on the same column so filtering on
        // "show me every privilege escalation" is one WHERE clause, not two.
        String action = wanted ? "user.admin_grant" : "user.admin_revoke";
        audit.logUpdate(a.principal(), action, "User:" + u.name + " (" + u.id + ")",
                Map.of("isAdmin", !wanted), Map.of("isAdmin", wanted));
        return UserDto.Response.from(u);
    }

    /**
     * Set (non-blank, min 8 chars) or clear (blank) a user's local password (F-01a).
     * Setting enables local email+password login; clearing disables it (OIDC/ENV only).
     * The password is never echoed back and never audited in plaintext.
     *
     * <p><b>session-revoke-on-password-change:</b> every other session of
     * this account ends — a password change/reset that leaves an existing
     * session running defeats the point, most acutely when an admin resets
     * a compromised account's password while the attacker's own session
     * carries on for up to {@link de.chriscohnen.islandr.auth.SessionService#TTL}.
     * The one exception is the caller's own current session, reachable only
     * when an admin targets their own id: changing your own password must
     * not log you out of the tab you changed it from.
     */
    @PUT
    @Path("/{id}/password")
    @Transactional
    public UserDto.PasswordChangeResponse setPassword(@Context ContainerRequestContext ctx,
                                        @PathParam("id") String id,
                                        UserDto.PasswordRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        User u = User.findById(id);
        if (u == null) throw new NotFoundException("user not found: " + id);
        de.chriscohnen.islandr.auth.Session current =
                (de.chriscohnen.islandr.auth.Session) ctx.getProperty(de.chriscohnen.islandr.auth.SessionFilter.CTX_SESSION);
        String keepSessionId = (current != null && id.equals(a.userId())) ? current.id : null;

        String pw = body != null ? body.password() : null;
        if (pw == null || pw.isBlank()) {
            if (u.passwordHash == null) return new UserDto.PasswordChangeResponse(UserDto.Response.from(u), 0); // no-op, no audit
            u.passwordHash = null;
            int revoked = sessions.revokeAllForUser(u.id, keepSessionId);
            audit.logUpdate(a.principal(), "user.password_reset", "User:" + u.name + " (" + u.id + ")",
                    Map.of("hadPassword", true), Map.of("hadPassword", false, "sessionsRevoked", revoked));
            return new UserDto.PasswordChangeResponse(UserDto.Response.from(u), revoked);
        }
        if (pw.length() < 8) {
            throw new jakarta.ws.rs.BadRequestException("password must be at least 8 characters");
        }
        u.passwordHash = passwordHasher.hash(pw);
        int revoked = sessions.revokeAllForUser(u.id, keepSessionId);
        audit.logUpdate(a.principal(), "user.password_set", "User:" + u.name + " (" + u.id + ")",
                Map.of(), Map.of("passwordSet", true, "sessionsRevoked", revoked));
        return new UserDto.PasswordChangeResponse(UserDto.Response.from(u), revoked);
    }

    @PUT
    @Path("/{id}/nickname")
    @Transactional
    public UserDto.Response setNickname(@Context ContainerRequestContext ctx,
                                        @PathParam("id") String id,
                                        UserDto.NicknameRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        User u = User.findById(id);
        if (u == null) throw new NotFoundException("user not found: " + id);
        String prev = u.nickname;
        u.nickname = (body != null && body.nickname() != null && !body.nickname().isBlank())
                ? body.nickname().trim() : null;
        audit.logUpdate(a.principal(), "user.nickname_set", "User:" + u.id,
                Map.of("nickname", prev == null ? "" : prev),
                Map.of("nickname", u.nickname == null ? "" : u.nickname));
        return UserDto.Response.from(u);
    }

    /**
     * Releases the account's single sign-on link (oidc-unlink). The next
     * login on a confirmed address links it afresh, as it would a local
     * account.
     *
     * <p>Needed since oidc-email-link-verified: a login never re-points an
     * account that is already linked, because that re-pointing was how an
     * unconfirmed address could take one over. It was also how switching the
     * identity provider used to carry every account across by itself. Now an
     * admin decides, per account, that it may be linked again. Sessions are
     * left alone — they belong to the person, and the next login decides.
     */
    @DELETE
    @Path("/{id}/oidc-link")
    @Transactional
    public UserDto.Response unlinkOidc(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        AuthContext a = Auth.requireAdmin(ctx);
        User u = User.findById(id);
        if (u == null) throw new NotFoundException("user not found: " + id);
        if (u.oidcProvider == null && u.oidcSubject == null) return UserDto.Response.from(u);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("oidcProvider", u.oidcProvider);
        before.put("oidcCustomProviderId", u.oidcCustomProviderId);
        u.oidcProvider = null;
        u.oidcSubject = null;
        u.oidcCustomProviderId = null;
        audit.logUpdate(a.principal(), "user.oidc_unlink", "User:" + u.name + " (" + u.id + ")",
                before, Map.of("oidcProvider", "none"));
        return UserDto.Response.from(u);
    }

    @DELETE
    @Path("/{id}")
    @Transactional
    public Response delete(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        AuthContext a = Auth.requireAdmin(ctx);
        User u = User.findById(id);
        if (u == null) throw new NotFoundException("user not found: " + id);
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("name", u.name);
        before.put("email", u.email);
        before.put("isAdmin", u.isAdmin);
        events.deleted(u, a.principal(), UserEvents.SOURCE_LOCAL);
        // Read first: the port shares hang on the devices that go next.
        Map<String, Object> cascade = deletions.ofUser(id);
        before.put("devices", access.deleteDevices(id));
        before.putAll(cascade);
        u.delete();
        audit.logDelete(a.principal(), "user.delete", "User:" + u.name + " (" + id + ")", before);
        // The FK cascade takes the role links and direct grants; the user-bound
        // accept rules need to vanish from nftables.
        rulesets.recomputeFromHook();
        return Response.noContent().build();
    }
}
