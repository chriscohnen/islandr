package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * ssh-default-user: an SSH or SFTP port may carry the login name its portal link signs in as.
 * A name only; any other protocol drops it; characters that could reshape the address are refused.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
class PortDefaultUserTest {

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
            Site s = Site.createNew("DefUser-" + System.nanoTime(), "10.97.5.0/24", null);
            s.persist();
            siteId = s.id;
            resourceId = resources.create(s.id, new ResourceDto.UpsertRequest("box", "10.97.5.10", null, "server",
                    "", false, null, null, null, null)).id;
        });
    }

    private ResourceDto.PortRequest port(int port, String protocol, String user) {
        return new ResourceDto.PortRequest(port, null, "tcp", protocol, null, null,
                true, false, "native", null, null, null, null, user, null, null);
    }

    private ResourcePort add(ResourceDto.PortRequest req) {
        return QuarkusTransaction.requiringNew().call(() -> resources.addPort(resourceId, req));
    }

    @Test
    void anSshPort_keepsItsUser() {
        resource();
        assertThat(add(port(22, "SSH", "deploy")).defaultUser).isEqualTo("deploy");
    }

    @Test
    void anSftpPort_keepsItsUser() {
        resource();
        assertThat(add(port(2222, "SFTP", " svc.backup ")).defaultUser).isEqualTo("svc.backup");
    }

    @Test
    void otherProtocols_dropTheUser() {
        resource();
        assertThat(add(port(443, "HTTPS", "deploy")).defaultUser).isNull();
    }

    @Test
    void aBlankUser_meansNone() {
        resource();
        assertThat(add(port(22, "SSH", "  ")).defaultUser).isNull();
    }

    @Test
    void changingTheProtocol_clearsTheUser() {
        resource();
        ResourcePort p = add(port(22, "SSH", "deploy"));
        ResourcePort changed = QuarkusTransaction.requiringNew().call(() ->
                resources.updatePort(p.id, port(22, "CUSTOM", "deploy")));
        assertThat(changed.defaultUser).isNull();
    }

    /** port-also-sftp: SFTP rides on SSH, so only an SSH port may offer it too. */
    @Test
    void alsoSftp_isKeptOnAnSshPortOnly() {
        resource();
        ResourceDto.PortRequest ssh = new ResourceDto.PortRequest(22, null, "tcp", "SSH", null, null,
                true, false, "native", null, null, null, null, "deploy", null, true);
        assertThat(add(ssh).alsoSftp).isTrue();

        ResourceDto.PortRequest web = new ResourceDto.PortRequest(8443, null, "tcp", "HTTPS", null, null,
                true, false, "native", null, null, null, null, null, null, true);
        assertThat(add(web).alsoSftp).as("not an SSH port").isFalse();
    }

    @Test
    void alsoSftp_isDroppedWhenThePortIsNoLongerSsh() {
        resource();
        ResourcePort p = add(new ResourceDto.PortRequest(22, null, "tcp", "SSH", null, null,
                true, false, "native", null, null, null, null, null, null, true));
        ResourcePort changed = QuarkusTransaction.requiringNew().call(() -> resources.updatePort(p.id,
                new ResourceDto.PortRequest(22, null, "tcp", "CUSTOM", null, null,
                        true, false, "native", null, null, null, null, null, null, true)));
        assertThat(changed.alsoSftp).isFalse();
    }

    @Test
    void charactersThatReshapeTheAddress_areRefused() {
        resource();
        for (String bad : new String[] {"a b", "x@y", "a/b", "user:pw", "a\\b"}) {
            given().contentType("application/json")
                    .body("{\"port\":22,\"transport\":\"tcp\",\"protocol\":\"SSH\",\"defaultUser\":\"" + bad.replace("\\", "\\\\") + "\"}")
                    .when().post("/api/v1/resources/" + resourceId + "/ports")
                    .then().statusCode(400);
        }
    }
}
