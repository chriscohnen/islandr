package de.chriscohnen.islandr.admin;

import de.chriscohnen.islandr.apikey.ApiKeyScope;
import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.auth.Auth;
import de.chriscohnen.islandr.auth.AuthContext;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;

import java.util.Map;

@Path("/api/v1/admin/config")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class ConfigResource {

    @Inject
    ConfigService configService;

    @Inject
    AuditService audit;

    @GET
    @Path("/export")
    public ConfigExportDto.Export export(
            @Context ContainerRequestContext ctx,
            @QueryParam("includePrivateKeys") @DefaultValue("false") boolean includePrivateKeys,
            @QueryParam("includePresharedKeys") @DefaultValue("true") boolean includePresharedKeys) {
        AuthContext a = Auth.requireScope(ctx, ApiKeyScope.CONFIG_EXPORT);
        ConfigExportDto.Export file = configService.export(includePrivateKeys, includePrivateKeys || includePresharedKeys);
        // The file is the one place every credential of the install can leave it; say who took it and with what.
        audit.logEvent(a.principal(), "config.export", "Config", Map.of("complete", includePrivateKeys, "presharedKeys", includePrivateKeys || includePresharedKeys));
        return file;
    }

    @POST
    @Path("/import")
    public ConfigExportDto.ImportResult importConfig(
            @Context ContainerRequestContext ctx,
            ConfigExportDto.Export payload) {
        AuthContext a = Auth.requireScope(ctx, ApiKeyScope.CONFIG_IMPORT);
        if (payload == null) throw new BadRequestException("request body required");
        ConfigExportDto.ImportResult result = configService.importConfig(payload);
        audit.logEvent(a.principal(), "config.import", "Config",
                Map.of("users", result.users(), "peers", result.peers(), "complete", payload.privateKeysIncluded()));
        return result;
    }
}
