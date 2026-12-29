package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.user.User;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;

/**
 * GET /api/v1/acl/atlas — the Atlas view's global graph: every User, every
 * Resource, and one edge per contributing grant (role, type-grant, or
 * direct user-grant per ADR-0024). Unlike the earlier per-user version,
 * there is no userId path/query param — the graph always covers everyone.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class AtlasResourceTest {

    @PersistenceContext EntityManager em;
    @Inject RoleBootstrap roleBootstrap;

    @BeforeEach
    void wipe() { wipeAll(); }

    @AfterEach
    void cleanup() { wipeAll(); }

    @Transactional
    void wipeAll() {
        em.createNativeQuery("DELETE FROM user_resource_grant_ports").executeUpdate();
        UserResourceGrant.deleteAll();
        em.createNativeQuery("DELETE FROM site_resource_grant_ports").executeUpdate();
        SiteResourceGrant.deleteAll();
        RoleResourceTypeGrant.deleteAll();
        em.createNativeQuery("DELETE FROM role_resource_grant_ports").executeUpdate();
        RoleResourceGrant.deleteAll();
        em.createNativeQuery("DELETE FROM user_roles").executeUpdate();
        ResourcePort.deleteAll();
        Resource.deleteAll();
        Site.deleteAll();
        Role.deleteAll();
        User.delete("email like ?1", "atlas-test-%");
        // Role.deleteAll() also removes the RoleBootstrap-seeded "Everyone"
        // auto_all role. Reseed it (empty, no grants — same as the real
        // seed) so the invariant "exactly one auto_all role always exists"
        // keeps holding for whatever test runs next; its absence otherwise
        // flakes ConfigImportRoundTripTest depending on suite execution
        // order. Safe here: no test in this class names its own role
        // "Everyone" (they use "atlas-test-everyone"), and an inert
        // grant-less role contributes zero edges to any assertion below.
        roleBootstrap.seedEveryoneRole();
    }

    @Test
    void atlas_userWithZeroResources_stillListedAsUserNode() {
        seedUserOnly();

        given().when().get("/api/v1/acl/atlas")
                .then().statusCode(200)
                .body("users.find { it.name == 'atlas-test-nopeers' }", org.hamcrest.Matchers.notNullValue())
                .body("users.find { it.name == 'atlas-test-nopeers' }.email", is("atlas-test-nopeers@example.test"))
                .body("resources", hasSize(0))
                .body("edges", hasSize(0));
    }

    @Transactional
    void seedUserOnly() {
        User user = User.createNew("atlas-test-nopeers", "atlas-test-nopeers@example.test");
        user.persist();
    }

    @Test
    void atlas_roleGrant_fansOutToEveryUserWithThatRole() {
        String[] userIds = seedTwoUsersOneRole();

        given().when().get("/api/v1/acl/atlas")
                .then().statusCode(200)
                .body("edges.findAll { it.kind == 'role' }", hasSize(2))
                .body("edges[0].roleName", is("Printing"))
                .body("edges.findAll { it.kind == 'role' }.subjectType",
                        org.hamcrest.Matchers.everyItem(is("user")))
                .body("edges.findAll { it.kind == 'role' }.subjectId",
                        org.hamcrest.Matchers.containsInAnyOrder(userIds[0], userIds[1]));
    }

    @Transactional
    String[] seedTwoUsersOneRole() {
        User userA = User.createNew("atlas-test-a", "atlas-test-a@example.test");
        userA.persist();
        User userB = User.createNew("atlas-test-b", "atlas-test-b@example.test");
        userB.persist();
        Role role = Role.createNew("Printing", null);
        role.persist();
        em.createNativeQuery("INSERT INTO user_roles (user_id, role_id) VALUES (?1, ?2)")
                .setParameter(1, userA.id).setParameter(2, role.id).executeUpdate();
        em.createNativeQuery("INSERT INTO user_roles (user_id, role_id) VALUES (?1, ?2)")
                .setParameter(1, userB.id).setParameter(2, role.id).executeUpdate();
        Site site = Site.createNew("atlas-test-site", "10.63.0.0/16", null);
        site.persist();
        Resource res = Resource.createNew(site.id, "LaserJet", "10.63.0.5", null, "printer");
        res.persist();
        RoleResourceGrant.createNew(role.id, res.id, true).persist();
        return new String[] { userA.id, userB.id };
    }

    // ADR-0025: the Atlas frontend needs the gateway peer's own name (not just its
    // id) to label the on-rim diamond and drive the "ping the site peer" action —
    // both the SiteNode and the ResourceNode carry it, populated via the same
    // sites->peers join either way.
    @Test
    void atlas_siteWithGatewayPeer_carriesPeerNameOnBothSiteAndResourceNodes() {
        String[] ids = seedSiteWithGatewayPeerAndResource();

        given().when().get("/api/v1/acl/atlas")
                .then().statusCode(200)
                .body("sites.find { it.id == '" + ids[0] + "' }.gatewayPeerName", is("atlas-test-gateway"))
                .body("resources.find { it.id == '" + ids[1] + "' }.siteGatewayPeerName", is("atlas-test-gateway"));
    }

    @Transactional
    String[] seedSiteWithGatewayPeerAndResource() {
        de.chriscohnen.islandr.peer.Peer gw = de.chriscohnen.islandr.peer.Peer.createNew(
                null, "atlas-test-gateway", "ATLASGWKEY".repeat(5).substring(0, 43) + "=", "10.64.0.1");
        gw.persist();
        Site site = Site.createNew("atlas-test-gw-site", "10.64.0.0/16", null);
        site.gatewayPeerId = gw.id;
        site.persist();
        Resource res = Resource.createNew(site.id, "atlas-test-gw-resource", "10.64.0.5", null, "computer");
        res.persist();
        return new String[] { site.id, res.id };
    }

    @Test
    void atlas_autoAllRole_fansOutWithoutExplicitMembership() {
        // Note: other real users (e.g. the bootstrap admin, not scoped by
        // wipeAll's "atlas-test-%" email filter) are also implicit members
        // of an autoAll role, so more than one edge to this resource may
        // exist — this asserts the seeded user's edge is among them,
        // proving the autoAll union fired for a user with zero explicit
        // user_roles rows, rather than asserting an exact edge count.
        String[] ids = seedAutoAllRoleGrant();
        String userId = ids[0], resourceId = ids[1];

        given().when().get("/api/v1/acl/atlas")
                .then().statusCode(200)
                .body("edges.findAll { it.resourceId == '" + resourceId + "' }.subjectId",
                        org.hamcrest.Matchers.hasItem(userId))
                .body("edges.find { it.subjectId == '" + userId + "' }.kind", is("role"))
                .body("edges.find { it.subjectId == '" + userId + "' }.resourceId", is(resourceId));
    }

    @Transactional
    String[] seedAutoAllRoleGrant() {
        // No user_roles row at all — membership comes only from autoAll.
        User user = User.createNew("atlas-test-autoall", "atlas-test-autoall@example.test");
        user.persist();
        Role role = Role.createNew("atlas-test-everyone", null);
        role.autoAll = true;
        role.persist();
        Site site = Site.createNew("atlas-test-autoall-site", "10.66.0.0/16", null);
        site.persist();
        Resource res = Resource.createNew(site.id, "Scanner", "10.66.0.5", null, "printer");
        res.persist();
        RoleResourceGrant.createNew(role.id, res.id, true).persist();
        return new String[] { user.id, res.id };
    }

    @Test
    void atlas_directUserGrant_taggedUserDirect_noRole() {
        String userId = seedDirectGrant();

        given().when().get("/api/v1/acl/atlas")
                .then().statusCode(200)
                .body("edges", hasSize(1))
                .body("edges[0].kind", is("user-direct"))
                .body("edges[0].subjectType", is("user"))
                .body("edges[0].subjectId", is(userId))
                .body("edges[0].roleId", org.hamcrest.Matchers.nullValue());
    }

    @Transactional
    String seedDirectGrant() {
        User user = User.createNew("atlas-test-direct", "atlas-test-direct@example.test");
        user.persist();
        Site site = Site.createNew("atlas-test-direct-site", "10.64.0.0/16", null);
        site.persist();
        Resource res = Resource.createNew(site.id, "NAS", "10.64.0.5", null, "nas");
        res.persist();
        UserResourceGrant.createNew(user.id, res.id, true).persist();
        return user.id;
    }

    @Test
    void atlas_typeGrant_taggedTypeGrant() {
        seedTypeGrant();

        given().when().get("/api/v1/acl/atlas")
                .then().statusCode(200)
                .body("edges", hasSize(1))
                .body("edges[0].kind", is("type-grant"))
                .body("edges[0].allPorts", is(true));
    }

    @Transactional
    void seedTypeGrant() {
        User user = User.createNew("atlas-test-typegrant", "atlas-test-typegrant@example.test");
        user.persist();
        Role role = Role.createNew("atlas-test-typerole", null);
        role.persist();
        em.createNativeQuery("INSERT INTO user_roles (user_id, role_id) VALUES (?1, ?2)")
                .setParameter(1, user.id).setParameter(2, role.id).executeUpdate();
        Site site = Site.createNew("atlas-test-typesite", "10.65.0.0/16", null);
        site.persist();
        Resource res = Resource.createNew(site.id, "LaserJet2", "10.65.0.5", null, "printer");
        res.persist();
        RoleResourceTypeGrant.createNew(role.id, site.id, "printer").persist();
    }

    @Test
    void atlas_directSiteGrant_taggedSiteDirect_subjectIsSite() {
        String siteId = seedDirectSiteGrant();

        given().when().get("/api/v1/acl/atlas")
                .then().statusCode(200)
                .body("edges", hasSize(1))
                .body("edges[0].kind", is("site-direct"))
                .body("edges[0].subjectType", is("site"))
                .body("edges[0].subjectId", is(siteId))
                .body("edges[0].roleId", org.hamcrest.Matchers.nullValue());
    }

    @Transactional
    String seedDirectSiteGrant() {
        Site grantingSite = Site.createNew("atlas-test-site-direct", "10.67.0.0/16", null);
        grantingSite.persist();
        Site resourceSite = Site.createNew("atlas-test-site-direct-res", "10.68.0.0/16", null);
        resourceSite.persist();
        Resource res = Resource.createNew(resourceSite.id, "NAS2", "10.68.0.5", null, "nas");
        res.persist();
        SiteResourceGrant.createNew(grantingSite.id, res.id, true).persist();
        return grantingSite.id;
    }

    @Test
    void atlas_networkGrant_taggedNetworkGrant_resourceIdNull_siteIdSet() {
        String[] ids = seedNetworkGrant();
        String userId = ids[0], siteId = ids[1];

        given().when().get("/api/v1/acl/atlas")
                .then().statusCode(200)
                .body("edges.findAll { it.kind == 'network-grant' }", hasSize(1))
                .body("edges.find { it.kind == 'network-grant' }.subjectType", is("user"))
                .body("edges.find { it.kind == 'network-grant' }.subjectId", is(userId))
                .body("edges.find { it.kind == 'network-grant' }.siteId", is(siteId))
                .body("edges.find { it.kind == 'network-grant' }.resourceId", org.hamcrest.Matchers.nullValue());
    }

    @Transactional
    String[] seedNetworkGrant() {
        User user = User.createNew("atlas-test-networkgrant", "atlas-test-networkgrant@example.test");
        user.persist();
        Role role = Role.createNew("atlas-test-networkrole", null);
        role.persist();
        em.createNativeQuery("INSERT INTO user_roles (user_id, role_id) VALUES (?1, ?2)")
                .setParameter(1, user.id).setParameter(2, role.id).executeUpdate();
        Site site = Site.createNew("atlas-test-networksite", "10.69.0.0/16", null);
        site.persist();
        RoleNetworkGrant.createNew(role.id, site.id).persist();
        return new String[] { user.id, site.id };
    }

    // The whole point of a network grant: a site with zero resources still
    // needs to appear as a circle-worthy site (via the sites[] list already
    // returned regardless of resources) once it holds a network grant, the
    // same way a site-direct grant already forces circle-worthiness in the
    // frontend's own grantingSiteIds check — this test only proves the graph
    // returns the edge/site data needed for that; the frontend circle logic
    // itself is covered in Task 11's manual verification.
    @Test
    void atlas_networkGrant_onSiteWithZeroResources_stillProducesEdgeAndSiteNode() {
        String[] ids = seedNetworkGrant();
        String siteId = ids[1];

        given().when().get("/api/v1/acl/atlas")
                .then().statusCode(200)
                .body("edges.findAll { it.kind == 'network-grant' }", hasSize(1))
                .body("sites.find { it.id == '" + siteId + "' }", org.hamcrest.Matchers.notNullValue());
    }

    /**
     * The Hub node's own tunnel address (network+1 of wgSubnet, the diagram's hover
     * target) must always be present so AtlasDiagram's Hub hover has something
     * concrete to show, regardless of whether the graph has any users/resources yet.
     */
    @Test
    void atlas_hubIp4_matchesSettingsWgSubnetServerAddress() {
        String expected = QuarkusTransaction.requiringNew().call(() -> {
            de.chriscohnen.islandr.settings.Settings s =
                    de.chriscohnen.islandr.settings.Settings.findById(de.chriscohnen.islandr.settings.Settings.SINGLETON_ID);
            return de.chriscohnen.islandr.peer.IpSubnet.parse(s.wgSubnet).networkAddress();
        });

        given().when().get("/api/v1/acl/atlas")
                .then().statusCode(200)
                .body("hubIp4", is(expected));
    }
}
