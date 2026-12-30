package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.auth.AdminSessionExtension;
import de.chriscohnen.islandr.firewall.MockNftablesAdapter;
import de.chriscohnen.islandr.firewall.NftablesAdapter;
import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.wg.MockWgAdapter;
import de.chriscohnen.islandr.wg.WgAdapter;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * BR-054: in a container install the host proxy applies every change, whatever the "pause firewall
 * writes" switch says, and the switch is on by default there too. So nothing may offer it, claim it,
 * or leave work undone because of it.
 */
@QuarkusTest
@ExtendWith(AdminSessionExtension.class)
@TestProfile(PauseBehindTheProxyTest.RepushOn.class)
class PauseBehindTheProxyTest {

    public static final class RepushOn implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("islandr.wg.drift-repush-enabled", "true");
        }
    }

    private static final String KEY = "PrOxYpAuSe000000000000000000000000000000000=";

    @Inject SettingsService settings;
    @Inject ActivityPoller poller;
    @Inject WgAdapter wg;

    private boolean savedSwitch;

    @BeforeEach
    void switchOnAndOneDevice() {
        savedSwitch = QuarkusTransaction.requiringNew().call(() -> {
            boolean old = settings.get().firewallDryRun;
            settings.get().firewallDryRun = true;
            Peer p = Peer.createNew(null, "proxy-pause", KEY, "10.78.0.11");
            p.type = "client";
            p.enabled = true;
            p.persist();
            return old;
        });
        interfaceCameBackEmpty();
    }

    @AfterEach
    void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            settings.get().firewallDryRun = savedSwitch;
            Peer.delete("name", "proxy-pause");
        });
        interfaceCameBackEmpty();
    }

    @Test
    void behindTheProxy_theSwitchIsNeitherOfferedNorReported() {
        behindTheProxy();
        given().when().get("/api/v1/settings").then().statusCode(200)
                .body("firewallPauseSupported", is(false))
                .body("firewallDryRun", is(true));
        given().when().get("/api/v1/dashboard").then().statusCode(200)
                .body("setup.firewallDryRun", is(false));
        given().when().get("/api/v1/firewall").then().statusCode(200).body("dryRun", is(false));
    }

    @Test
    void onANativeInstall_bothStayAsTheyWere() {
        given().when().get("/api/v1/settings").then().statusCode(200)
                .body("firewallPauseSupported", is(true));
        given().when().get("/api/v1/dashboard").then().statusCode(200)
                .body("setup.firewallDryRun", is(true));
    }

    @Test
    void behindTheProxy_devicesComeBackAfterTheInterfaceWasReloaded() {
        behindTheProxy();
        poller.tick();
        assertThat(onTheInterface()).isTrue();
    }

    @Test
    void onANativeInstall_thePausedHubStaysUntouched() {
        poller.tick();
        assertThat(onTheInterface()).isFalse();
    }

    private static void behindTheProxy() {
        QuarkusMock.installMockForType(new MockNftablesAdapter() {
            @Override
            public boolean honoursPause() {
                return false;
            }
        }, NftablesAdapter.class);
    }

    private MockWgAdapter mock() {
        return (MockWgAdapter) ClientProxy.unwrap(wg);
    }

    private void interfaceCameBackEmpty() {
        mock().reset();
    }

    private boolean onTheInterface() {
        return mock().showPeers("wg0").stream().anyMatch(p -> KEY.equals(p.publicKey()));
    }
}
