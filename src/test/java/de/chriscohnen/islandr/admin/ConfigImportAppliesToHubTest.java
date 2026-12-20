package de.chriscohnen.islandr.admin;

import de.chriscohnen.islandr.firewall.MockNftablesAdapter;
import de.chriscohnen.islandr.firewall.NftablesAdapter;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.user.User;
import de.chriscohnen.islandr.wg.WgAdapter;
import io.quarkus.arc.ClientProxy;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * rev-import-restore-apply: an import or restore wrote the database and nothing else. A device that
 * the file no longer enables stayed on the WireGuard interface with its tunnel, and the firewall
 * kept describing the old state until an unrelated change recomputed it.
 */
@QuarkusTest
class ConfigImportAppliesToHubTest {

    @Inject ConfigService configService;
    @Inject WgAdapter wg;
    @Inject NftablesAdapter nftAdapter;
    @ConfigProperty(name = "islandr.wg.interface") String iface;

    private static final java.util.concurrent.atomic.AtomicInteger nextIp = new java.util.concurrent.atomic.AtomicInteger();

    private final List<String> userIds = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();

    @AfterEach
    void cleanup() {
        QuarkusTransaction.requiringNew().run(() -> {
            for (String id : userIds) {
                Peer.delete("userId", id);
                User.deleteById(id);
            }
        });
        for (String k : keys) {
            try { wg.removePeer(iface, k); } catch (RuntimeException ignore) { }
        }
    }

    private MockNftablesAdapter nft() {
        return (MockNftablesAdapter) ClientProxy.unwrap(nftAdapter);
    }

    private static String newKey() {
        byte[] b = new byte[32];
        new java.security.SecureRandom().nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    private String addDevice(String tag) {
        String key = newKey();
        keys.add(key);
        String ip = QuarkusTransaction.requiringNew().call(() -> {
            User u = User.createNew("Restore " + tag, "restore-" + tag + "-" + UUID.randomUUID() + "@example.test");
            u.persist();
            userIds.add(u.id);
            Peer p = Peer.createNew(u.id, tag + "-device", key, "10.78." + (nextIp.get() / 250) + "." + (1 + nextIp.getAndIncrement() % 250));
            p.persist();
            return p.assignedIp;
        });
        wg.setPeer(iface, key, ip + "/32", null);
        return key;
    }

    private boolean onInterface(String key) {
        return wg.showPeers(iface).stream().anyMatch(s -> s.publicKey().equals(key));
    }

    @Test
    void aDeviceTheFileDoesNotHaveLeavesTheInterface_andTheKeptOnesStay() {
        String kept = addDevice("kept");
        ConfigExportDto.Export file = QuarkusTransaction.requiringNew().call(() -> configService.export(false));
        String gone = addDevice("gone");
        assertThat(onInterface(gone)).isTrue();

        QuarkusTransaction.requiringNew().run(() -> configService.importConfig(file));

        assertThat(onInterface(gone)).as("not in the file, so not on the interface").isFalse();
        assertThat(onInterface(kept)).as("in the file and enabled, so pushed").isTrue();
    }

    @Test
    void aDeviceTheFileDisablesLeavesTheInterface() {
        String key = addDevice("off");
        QuarkusTransaction.requiringNew().run(() -> {
            Peer p = Peer.find("publicKey", key).firstResult();
            p.enabled = false;
        });
        ConfigExportDto.Export file = QuarkusTransaction.requiringNew().call(() -> configService.export(false));
        QuarkusTransaction.requiringNew().run(() -> {
            Peer p = Peer.find("publicKey", key).firstResult();
            p.enabled = true;
        });
        wg.setPeer(iface, key, "10.8.0.250/32", null);

        QuarkusTransaction.requiringNew().run(() -> configService.importConfig(file));

        assertThat(onInterface(key)).isFalse();
    }

    @Test
    void anImportRebuildsTheRuleset() {
        addDevice("rules");
        ConfigExportDto.Export file = QuarkusTransaction.requiringNew().call(() -> configService.export(false));
        int before = nft().applyCount;

        QuarkusTransaction.requiringNew().run(() -> configService.importConfig(file));

        assertThat(nft().applyCount).isGreaterThan(before);
    }

    @Test
    void aPeerOnTheInterfaceThatIslandrNeverKnewIsLeftAlone() {
        ConfigExportDto.Export file = QuarkusTransaction.requiringNew().call(() -> configService.export(false));
        String foreign = newKey();
        keys.add(foreign);
        wg.setPeer(iface, foreign, "10.8.0.251/32", null);

        QuarkusTransaction.requiringNew().run(() -> configService.importConfig(file));

        assertThat(onInterface(foreign)).as("ADR-0030: a hand-added peer is not Islandr's").isTrue();
    }
}
