package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.user.User;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * "My access" draws the edge hubs its user's networks hang from, and no others: a location behind
 * which nothing is granted is as absent as a network without a grant.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class MyAccessTopologyEdgeHubTest {

    private String userId, grantedEdgeId, otherEdgeId, grantedSiteId, otherSiteId;

    @AfterEach
    @Transactional
    void cleanup() {
        UserResourceGrant.delete("userId", userId);
        for (String id : new String[] {grantedSiteId, otherSiteId}) {
            Resource.delete("siteId", id);
            Site.deleteById(id);
        }
        EdgeHub.deleteById(grantedEdgeId);
        EdgeHub.deleteById(otherEdgeId);
        User.deleteById(userId);
    }

    @Transactional
    void seed() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        User user = User.createNew("Portal Edge " + run, "portal-edge-" + run + "@example.test");
        user.persist();
        userId = user.id;
        EdgeHub granted = EdgeHub.createNew("Granted-" + run, 1.0, 1.0, null);
        granted.persist();
        grantedEdgeId = granted.id;
        EdgeHub other = EdgeHub.createNew("Other-" + run, 2.0, 2.0, null);
        other.persist();
        otherEdgeId = other.id;
        grantedSiteId = siteAt(grantedEdgeId, "Granted-Net-" + run, "10.97.1.0/24");
        otherSiteId = siteAt(otherEdgeId, "Other-Net-" + run, "10.97.2.0/24");
        Resource reachable = Resource.createNew(grantedSiteId, "reachable", "10.97.1.5", null, "computer");
        reachable.persist();
        Resource.createNew(otherSiteId, "not-granted", "10.97.2.5", null, "computer").persist();
        UserResourceGrant.createNew(userId, reachable.id, true).persist();
    }

    private static String siteAt(String edgeHubId, String name, String cidr) {
        Site site = Site.createNew(name, cidr, null);
        site.edgeHubId = edgeHubId;
        site.persist();
        return site.id;
    }

    @Test
    void topology_namesOnlyTheEdgeHubsOfGrantedNetworks() {
        seed();

        JsonPath body = given().queryParam("userId", userId)
                .when().get("/api/v1/acl/my-resources/topology").then().statusCode(200).extract().jsonPath();

        assertThat(body.getList("sites.id", String.class)).containsExactly(grantedSiteId);
        assertThat(body.getList("edgeHubs.id", String.class)).containsExactly(grantedEdgeId);
        // Whether an edge reports is the admin's business, not the user's.
        assertThat(body.getString("edgeHubs[0].reportState")).isNull();
    }
}
