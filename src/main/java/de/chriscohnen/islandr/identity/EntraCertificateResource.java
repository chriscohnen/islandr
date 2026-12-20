package de.chriscohnen.islandr.identity;

import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.auth.Auth;
import de.chriscohnen.islandr.auth.AuthContext;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;

/**
 * The hub's certificate for signing in to Microsoft Entra ID (entra-cert-auth). Admin only, and
 * every change is audited by what happened, never with key material: the private key leaves the
 * database for nothing but the token request.
 */
@Path("/api/v1/identity/providers/microsoft/certificate")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.WILDCARD)
public class EntraCertificateResource {

    private static final String TARGET = "OidcProvider:microsoft";

    @Inject EntraCertificateService service;
    @Inject OidcProviderService providers;
    @Inject MicrosoftConfigCheck check;
    @Inject AuditService audit;

    public record MethodRequest(String method) {}

    @GET
    public EntraCertificateService.Info get(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        return service.info();
    }

    @POST
    @Path("/generate")
    public EntraCertificateService.Info generate(@Context ContainerRequestContext ctx) {
        AuthContext actor = Auth.requireAdmin(ctx);
        EntraCertificateService.Info info = service.generate();
        audit.logEvent(actor.principal(), "oidc_provider.certificate_generate", TARGET,
                Map.of("sha256", info.active().sha256()));
        return info;
    }

    @POST
    @Path("/prepare")
    public EntraCertificateService.Info prepare(@Context ContainerRequestContext ctx) {
        AuthContext actor = Auth.requireAdmin(ctx);
        EntraCertificateService.Info info = service.prepareNext();
        audit.logEvent(actor.principal(), "oidc_provider.certificate_prepare", TARGET,
                Map.of("sha256", info.next().sha256()));
        return info;
    }

    @POST
    @Path("/switch")
    public EntraCertificateService.Info switchOver(@Context ContainerRequestContext ctx) {
        AuthContext actor = Auth.requireAdmin(ctx);
        EntraCertificateService.Info info = service.switchToNext();
        audit.logEvent(actor.principal(), "oidc_provider.certificate_switch", TARGET,
                Map.of("sha256", info.active().sha256()));
        return info;
    }

    @DELETE
    @Path("/next")
    public EntraCertificateService.Info discardNext(@Context ContainerRequestContext ctx) {
        AuthContext actor = Auth.requireAdmin(ctx);
        EntraCertificateService.Info info = service.discardNext();
        audit.logEvent(actor.principal(), "oidc_provider.certificate_discard", TARGET, Map.of());
        return info;
    }

    @PUT
    @Path("/method")
    @Consumes(MediaType.APPLICATION_JSON)
    public EntraCertificateService.Info method(@Context ContainerRequestContext ctx, MethodRequest body) {
        AuthContext actor = Auth.requireAdmin(ctx);
        if (body == null || body.method() == null) throw new BadRequestException("method is required");
        EntraCertificateService.Info info = service.setAuthMethod(body.method());
        audit.logEvent(actor.principal(), "oidc_provider.auth_method", TARGET, Map.of("method", info.authMethod()));
        return info;
    }

    @DELETE
    @Path("/secret")
    public EntraCertificateService.Info removeSecret(@Context ContainerRequestContext ctx) {
        AuthContext actor = Auth.requireAdmin(ctx);
        EntraCertificateService.Info info = service.removeSecret();
        audit.logEvent(actor.principal(), "oidc_provider.secret_remove", TARGET, Map.of());
        return info;
    }

    /** Asks Microsoft whether it accepts the certificate in use, or with {@code next=true} the replacement. */
    @POST
    @Path("/check")
    public MicrosoftConfigCheck.Check check(@Context ContainerRequestContext ctx,
                                            @QueryParam("next") boolean next) {
        AuthContext actor = Auth.requireAdmin(ctx);
        OidcProvider p = providers.get(OidcProvider.MICROSOFT);
        if (p.tenantId == null || p.tenantId.isBlank() || p.clientId == null || p.clientId.isBlank()) {
            throw new BadRequestException("tenant ID and client ID are needed to check the certificate");
        }
        if ((next ? p.nextCertPem : p.certPem) == null) throw new BadRequestException("no such certificate");
        MicrosoftConfigCheck.Check result = check.certificateCheck(p, next);
        audit.logEvent(actor.principal(), "oidc_provider.certificate_check", TARGET,
                Map.of("next", String.valueOf(next), "result", result.status()));
        return result;
    }

    /** The certificate to upload in Entra: PEM, public part only. */
    @GET
    @Path("/download")
    @Produces("application/x-pem-file")
    public Response download(@Context ContainerRequestContext ctx, @QueryParam("next") boolean next) {
        Auth.requireAdmin(ctx);
        String pem = service.certificatePem(next);
        return Response.ok(pem)
                .header("Content-Disposition", "attachment; filename=\"islandr-entra" + (next ? "-next" : "") + ".pem\"")
                .build();
    }
}
