package de.chriscohnen.islandr.proxy;

import de.chriscohnen.islandr.auth.Auth;
import de.chriscohnen.islandr.firewall.FirewallState;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;

import java.time.Instant;

/**
 * {@code GET /api/v1/enforcement/status} — whether the host enforcement plane is
 * reachable and applied (design §7). The Admin Console reads this to show the
 * "enforcement unavailable" banner when {@code status != active}, and the
 * per-change "saved, not yet enforced" hint. The {@code runtime} block carries
 * the container / socket-mode diagnostic for the Settings/Dashboard line.
 */
@Path("/api/v1/enforcement")
@Produces(MediaType.APPLICATION_JSON)
public class EnforcementResource {

    @Inject EnforcementStatus enforcement;
    @Inject ContainerDetector containerDetector;
    @Inject ProxyMode proxyMode;
    @Inject de.chriscohnen.islandr.firewall.BootTableState bootTable;

    public record Runtime(boolean container, boolean socketMode) {}

    /**
     * The fail-closed boot table (ADR-0031). {@code filtering} is the field
     * the console acts on: while it is true, WireGuard forwarding is dropped
     * regardless of what the ACL says — a state that otherwise looks exactly
     * like a routing fault (R-193, R-194).
     */
    public record BootTable(String handover, boolean filtering, Instant lastAttemptAt) {}

    /**
     * Whether the firewall took the last changes. While {@code failed}, the ruleset from
     * {@code lastOkAt} is still active and a withdrawn grant may still be open (R-202).
     */
    public record Firewall(boolean failed, Instant lastOkAt) {}

    public record StatusResponse(
            String status,
            Instant lastReconcileAt,
            Instant lastProbeAt,
            String lastError,
            Runtime runtime,
            BootTable bootTable,
            Firewall firewall) {}

    @GET
    @Path("/status")
    public StatusResponse status(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        FirewallState firewall = FirewallState.get();
        return new StatusResponse(
                enforcement.state().name().toLowerCase(),
                enforcement.lastReconcileAt(),
                enforcement.lastProbeAt(),
                enforcement.lastError(),
                new Runtime(containerDetector.inContainer(), proxyMode.isSocket()),
                new BootTable(bootTable.handover().name().toLowerCase(),
                        bootTable.stillFiltering(), bootTable.lastAttemptAt()),
                new Firewall(FirewallState.FAILED.equals(firewall.lastStatus), firewall.lastOkAt));
    }
}
