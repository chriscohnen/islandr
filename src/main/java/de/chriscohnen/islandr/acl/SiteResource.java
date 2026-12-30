package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.auth.Auth;
import de.chriscohnen.islandr.auth.AuthContext;
import de.chriscohnen.islandr.firewall.RulesetService;
import jakarta.inject.Inject;
import jakarta.validation.Valid;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Path("/api/v1/sites")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class SiteResource {

    @Inject SiteService sites;
    @Inject AuditService audit;
    @Inject DeletionAudit deletions;
    @Inject RulesetService rulesets;

    @GET
    public List<SiteDto.Response> list(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        Map<String, Long> counts = sites.resourceCountBySite();
        return sites.listAll().stream()
                .map(s -> sites.toResponse(s, counts.getOrDefault(s.id, 0L).intValue()))
                .toList();
    }

    @GET
    @Path("/{id}")
    public SiteDto.Response get(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        Auth.requireAdmin(ctx);
        Site s = sites.get(id);
        return sites.toResponse(s, (int) Resource.count("siteId", id));
    }

    @POST
    public Response create(@Context ContainerRequestContext ctx,
                           @Valid SiteDto.UpsertRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        Site s = sites.create(body);
        audit.logCreate(a.principal(), "site.create", "Site:" + s.name + " (" + s.id + ")",
                Map.of("name", s.name, "cidr", s.cidr,
                        "description", s.description == null ? "" : s.description,
                        "gatewayPeerId", s.gatewayPeerId == null ? "" : s.gatewayPeerId,
                        "edgeHubId", s.edgeHubId == null ? "" : s.edgeHubId,
                        "kind", s.kind));
        // egress-via-hub: an external site's masquerade rule lives in the
        // ruleset, so it has to follow the site, not wait for the next grant.
        if (s.isExternal()) rulesets.recomputeFromHook();
        return Response.created(UriBuilder.fromResource(SiteResource.class).path(s.id).build())
                .entity(sites.toResponse(s, 0))
                .build();
    }

    @GET
    @Path("/gateway-import-preview")
    public List<SiteDto.GatewayNetworkCandidate> gatewayImportPreview(@Context ContainerRequestContext ctx) {
        Auth.requireAdmin(ctx);
        return sites.gatewayImportPreview();
    }

    @POST
    @Path("/gateway-import")
    public List<SiteDto.GatewayImportResult> gatewayImport(@Context ContainerRequestContext ctx,
                                                           @Valid SiteDto.GatewayImportRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        List<SiteDto.GatewayImportResult> results = sites.gatewayImport(body.networks());
        for (SiteDto.GatewayImportResult r : results) {
            if (!"imported".equals(r.status())) continue;
            Site s = sites.get(r.siteId());
            audit.logCreate(a.principal(), "site.create", "Site:" + s.name + " (" + s.id + ")",
                    Map.of("name", s.name, "cidr", s.cidr, "source", "gateway-import",
                            "gatewayPeerId", s.gatewayPeerId == null ? "" : s.gatewayPeerId));
        }
        return results;
    }

    @PUT
    @Path("/{id}")
    public SiteDto.Response update(@Context ContainerRequestContext ctx,
                                   @PathParam("id") String id,
                                   @Valid SiteDto.UpsertRequest body) {
        AuthContext a = Auth.requireAdmin(ctx);
        Site before = sites.get(id);
        Map<String, Object> beforeMap = Map.of(
                "name", before.name, "cidr", before.cidr,
                "description", before.description == null ? "" : before.description,
                "gatewayPeerId", before.gatewayPeerId == null ? "" : before.gatewayPeerId,
                "edgeHubId", before.edgeHubId == null ? "" : before.edgeHubId,
                "kind", before.kind);
        boolean wasExternal = before.isExternal();
        List<String> cidrsBefore = before.allCidrs();
        Site after = sites.update(id, body);
        audit.logUpdate(a.principal(), "site.update", "Site:" + after.name + " (" + id + ")", beforeMap,
                Map.of("name", after.name, "cidr", after.cidr,
                        "description", after.description == null ? "" : after.description,
                        "gatewayPeerId", after.gatewayPeerId == null ? "" : after.gatewayPeerId,
                        "edgeHubId", after.edgeHubId == null ? "" : after.edgeHubId,
                        "kind", after.kind));
        // The ranges are rule text for every kind of network: an external one is masqueraded by
        // them, and a whole-network grant opens exactly them. The gateway decides whether this hub
        // renders the network's site-direct grants at all.
        if (wasExternal != after.isExternal() || !cidrsBefore.equals(after.allCidrs())
                || !beforeMap.get("gatewayPeerId").equals(after.gatewayPeerId == null ? "" : after.gatewayPeerId)) {
            rulesets.recomputeFromHook();
        }
        return sites.toResponse(after, (int) Resource.count("siteId", id));
    }

    @DELETE
    @Path("/{id}")
    public Response delete(@Context ContainerRequestContext ctx, @PathParam("id") String id) {
        AuthContext a = Auth.requireAdmin(ctx);
        Site before = sites.get(id);
        Map<String, Object> beforeMap = new LinkedHashMap<>();
        beforeMap.put("name", before.name);
        beforeMap.put("cidr", before.cidr);
        beforeMap.put("description", before.description == null ? "" : before.description);
        beforeMap.putAll(deletions.ofSite(id));
        sites.delete(id);
        audit.logDelete(a.principal(), "site.delete", "Site:" + before.name + " (" + id + ")", beforeMap);
        // Cascade kills the network grants; their rules need to vanish too.
        rulesets.recomputeFromHook();
        return Response.noContent().build();
    }
}
