package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * port-multi-links: a web port may list further links — a name and a path each, the scheme being
 * the port's own. Only HTTP/HTTPS ports keep them; the host is checked like the port's own.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class PortMultiLinksTest {

    @Inject ResourceService resources;

    private String siteId;
    private String resourceId;

    @AfterEach
    void cleanUp() {
        if (siteId == null) return;
        QuarkusTransaction.requiringNew().run(() -> {
            ResourcePort.delete("resourceId = ?1", resourceId);
            Resource.deleteById(resourceId);
            Site.deleteById(siteId);
        });
        siteId = null;
    }

    private void resource() {
        QuarkusTransaction.requiringNew().run(() -> {
            Site s = Site.createNew("MultiLink-" + System.nanoTime(), "10.97.6.0/24", null);
            s.persist();
            siteId = s.id;
            resourceId = resources.create(s.id, new ResourceDto.UpsertRequest("web", "10.97.6.10", null, "server",
                    "", false, null, null, null, null)).id;
        });
    }

    private ResourceDto.PortRequest port(String protocol, List<ResourceDto.PortLinkRequest> links) {
        return new ResourceDto.PortRequest(443, null, "tcp", protocol, null, null,
                true, false, "native", null, null, null, null, null, links, null);
    }

    private ResourceDto.PortLinkRequest link(String label, String host, String path) {
        return new ResourceDto.PortLinkRequest(label, host, path);
    }

    private ResourcePort add(ResourceDto.PortRequest req) {
        return QuarkusTransaction.requiringNew().call(() -> resources.addPort(resourceId, req));
    }

    private List<ResourcePortLink> links(String portId) {
        return QuarkusTransaction.requiringNew().call(() -> ResourcePortLink.forPort(portId));
    }

    @Test
    void aWebPort_keepsItsLinksInOrder() {
        resource();
        ResourcePort p = add(port("HTTPS", List.of(link("Grafana", null, "/grafana"), link("Wiki", "ip", "/wiki"))));
        assertThat(links(p.id)).extracting(l -> l.label).containsExactly("Grafana", "Wiki");
        assertThat(links(p.id)).extracting(l -> l.host).containsExactly(null, "ip");
        assertThat(links(p.id)).extracting(l -> l.path).containsExactly("/grafana", "/wiki");
    }

    @Test
    void anUpdateWithoutTheField_leavesTheLinksAlone_andAnEmptyListRemovesThem() {
        resource();
        ResourcePort p = add(port("HTTPS", List.of(link("Grafana", null, "/grafana"))));

        QuarkusTransaction.requiringNew().run(() -> resources.updatePort(p.id, port("HTTPS", null)));
        assertThat(links(p.id)).hasSize(1);

        QuarkusTransaction.requiringNew().run(() -> resources.updatePort(p.id, port("HTTPS", List.of())));
        assertThat(links(p.id)).isEmpty();
    }

    @Test
    void aPortThatIsNotWeb_keepsNoLinks() {
        resource();
        assertThat(links(add(port("SSH", List.of(link("x", null, "/x")))).id)).isEmpty();
    }

    @Test
    void changingAWebPortToAnotherProtocol_dropsItsLinks() {
        resource();
        ResourcePort p = add(port("HTTPS", List.of(link("Grafana", null, "/grafana"))));
        QuarkusTransaction.requiringNew().run(() -> resources.updatePort(p.id, port("CUSTOM", null)));
        assertThat(links(p.id)).isEmpty();
    }

    @Test
    void aHostThatIsNotTheResourcesOwn_isRefused() {
        resource();
        assertThatThrownBy(() -> add(port("HTTPS", List.of(link("x", "nonsense", "/x")))))
                .isInstanceOf(jakarta.ws.rs.WebApplicationException.class);
    }

    @Test
    void aPathWithoutALeadingSlash_isRefused_andTheApiReturnsTheLinks() {
        resource();
        given().contentType("application/json")
                .body("{\"port\":443,\"transport\":\"tcp\",\"protocol\":\"HTTPS\",\"links\":[{\"label\":\"x\",\"path\":\"app\"}]}")
                .when().post("/api/v1/resources/" + resourceId + "/ports").then().statusCode(400);

        given().contentType("application/json")
                .body("{\"port\":443,\"transport\":\"tcp\",\"protocol\":\"HTTPS\",\"links\":[{\"label\":\"App\",\"path\":\"/app\"}]}")
                .when().post("/api/v1/resources/" + resourceId + "/ports").then().statusCode(200)
                .body("links[0].label", org.hamcrest.Matchers.equalTo("App"))
                .body("links[0].path", org.hamcrest.Matchers.equalTo("/app"));
    }
}
