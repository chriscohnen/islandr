package de.chriscohnen.islandr.audit;

import de.chriscohnen.islandr.auth.Auth;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;

import java.time.Instant;
import java.util.List;

/**
 * Read-side of the audit log. Admin-only. Cursor pagination via
 * {@code ?before=<iso-timestamp>}: the first page omits it, every following
 * page passes the {@code createdAt} of the oldest entry it received.
 *
 * <p>Optional {@code ?actor} / {@code ?action} narrow the result. Both match
 * exactly (no substring search) — for free-text search across {@code meta_json},
 * use the frontend's client-side filter.
 */
@Path("/api/v1/audit")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class AuditResource {

    @Inject AuditService auditService;

    @GET
    public List<AuditDto.Response> list(@Context ContainerRequestContext ctx,
                                        @QueryParam("before") String beforeIso,
                                        @QueryParam("actor") String actor,
                                        @QueryParam("action") String action,
                                        @QueryParam("limit") Integer limit) {
        Auth.requireAdmin(ctx);

        Instant before = (beforeIso == null || beforeIso.isBlank()) ? null : parseIso(beforeIso);
        return auditService.query(before, actor, action, limit)
                .stream().map(AuditDto.Response::from).toList();
    }

    private static Instant parseIso(String iso) {
        try {
            return Instant.parse(iso);
        } catch (Exception ex) {
            throw new jakarta.ws.rs.BadRequestException(
                    "invalid 'before' timestamp; expected ISO-8601 (e.g. 2026-06-01T10:00:00Z)");
        }
    }
}
