package de.chriscohnen.islandr.crypto;

import de.chriscohnen.islandr.backup.BackupConfig;
import de.chriscohnen.islandr.crypto.StoredSecretsEncryption.Column;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An {@code ISLANDR_ENCRYPTION_KEY} added to a hub that already runs (BR-057). Before, only what was
 * saved afterwards was encrypted, and the backup key could not be reached at all without making a new
 * one, while the notice on the backup page was gone.
 */
@QuarkusTest
class StoredSecretsEncryptionTest {

    /** Credentials that stay readable in the database on purpose; everything else with such a name must be encrypted. */
    private static final Set<String> READABLE_ON_PURPOSE = Set.of(
            "oidc_providers.client_secret", "oidc_custom_providers.client_secret",
            "webhooks.secret", "webhooks.extra_header_value", "peers.preshared_key",
            "peers.private_key_pem");   // follows the retention setting, see below

    private static final String PEER = "stored-secret-probe";

    @Inject StoredSecretsEncryption stored;
    @Inject EntityManager em;
    @Inject EncryptionService encryption;

    private final Map<Column, Object> before = new LinkedHashMap<>();
    private String retentionBefore;

    @BeforeEach
    void remember() {
        QuarkusTransaction.requiringNew().run(() -> {
            if (BackupConfig.findById(BackupConfig.SINGLETON_ID) == null) new BackupConfig().persist();
            em.flush();
            for (Column c : StoredSecretsEncryption.COLUMNS) before.put(c, read(c));
            retentionBefore = (String) em.createNativeQuery("SELECT private_key_retention FROM settings").getSingleResult();
            retention("never");   // device keys other tests leave behind are not part of the count
        });
    }

    @AfterEach
    void putBack() {
        QuarkusTransaction.requiringNew().run(() -> {
            before.forEach(this::write);
            retention(retentionBefore);
            em.createNativeQuery("DELETE FROM peers WHERE id = '" + PEER + "'").executeUpdate();
        });
    }

    @Test
    void encryptsEveryReadableSecretAndKeepsItsValue() {
        tx(() -> StoredSecretsEncryption.COLUMNS.forEach(c -> write(c, "plain " + c.name())));

        assertThat(stored.encryptReadable()).isEqualTo(StoredSecretsEncryption.COLUMNS.size());

        tx(() -> {
            for (Column c : StoredSecretsEncryption.COLUMNS) {
                String now = (String) read(c);
                assertThat(encryption.isEncrypted(now)).as(c.toString()).isTrue();
                assertThat(encryption.decrypt(now)).as(c.toString()).isEqualTo("plain " + c.name());
            }
        });
        assertThat(stored.encryptReadable()).as("a second start has nothing left to do").isZero();
    }

    @Test
    void leavesAloneWhatIsEncryptedOrEmpty() {
        String foreign = HubEncryption.withKey(7).encrypt("sealed by another key");
        Column sealed = new Column("backup_config", "backup_key");
        Column empty = new Column("backup_config", "secret_key");
        Column none = new Column("backup_config", "access_key");
        tx(() -> {
            StoredSecretsEncryption.COLUMNS.forEach(c -> write(c, null));
            write(sealed, foreign);
            write(empty, "");
        });

        assertThat(stored.encryptReadable()).isZero();

        tx(() -> {
            assertThat(read(sealed)).isEqualTo(foreign);
            assertThat(read(empty)).isEqualTo("");
            assertThat(read(none)).isNull();
        });
    }

    // The setting decides about device keys: "plaintext" is a choice, "encrypted" a promise.
    @Test
    void deviceKeysFollowTheRetentionSetting() {
        tx(() -> {
            StoredSecretsEncryption.COLUMNS.forEach(c -> write(c, null));
            insertPeer("readable device key");
            retention("plaintext");
        });
        assertThat(stored.encryptReadable()).isZero();
        tx(() -> assertThat(deviceKey()).isEqualTo("readable device key"));

        tx(() -> retention("encrypted"));
        assertThat(stored.encryptReadable()).isPositive();
        tx(() -> assertThat(encryption.decrypt(deviceKey())).isEqualTo("readable device key"));
    }

    @Test
    void withoutAKeyNothingChanges() {
        tx(() -> StoredSecretsEncryption.COLUMNS.forEach(c -> write(c, "plain")));
        QuarkusMock.installMockForType(HubEncryption.withoutKey(), EncryptionService.class);

        assertThat(stored.encryptReadable()).isZero();

        tx(() -> StoredSecretsEncryption.COLUMNS.forEach(c -> assertThat(read(c)).isEqualTo("plain")));
    }

    // A key of the wrong length is loaded without complaint and fails only when used. The hub must still start.
    @Test
    void aKeyThatCannotBeUsedChangesNothingAndDoesNotStopTheStart() {
        tx(() -> StoredSecretsEncryption.COLUMNS.forEach(c -> write(c, "plain")));
        QuarkusMock.installMockForType(HubEncryption.withUnusableKey(), EncryptionService.class);

        assertThat(stored.encryptReadable()).isZero();

        tx(() -> StoredSecretsEncryption.COLUMNS.forEach(c -> assertThat(read(c)).isEqualTo("plain")));
    }

    // A credential column added later must be put on one list or the other.
    @Test
    void everyCredentialColumnOfTheSchemaIsAccountedFor() {
        Pattern credential = Pattern.compile("(secret|api_token|key_pem|service_account_json|preshared_key|access_key|secret_key|backup_key|header_value)$");
        List<String> unaccounted = new ArrayList<>();
        Set<String> known = new java.util.HashSet<>(READABLE_ON_PURPOSE);
        StoredSecretsEncryption.COLUMNS.forEach(c -> known.add(c.table() + "." + c.name()));
        tx(() -> {
            for (Object t : em.createNativeQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'").getResultList()) {
                for (Object col : em.createNativeQuery("SELECT name FROM pragma_table_info('" + t + "')").getResultList()) {
                    String name = t + "." + col;
                    if (credential.matcher(col.toString()).find() && !known.contains(name)) unaccounted.add(name);
                }
            }
        });
        assertThat(unaccounted).isEmpty();
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private static void tx(Runnable r) {
        QuarkusTransaction.requiringNew().run(r);
    }

    private Object read(Column c) {
        return em.createNativeQuery("SELECT " + c.name() + " FROM " + c.table() + " ORDER BY rowid LIMIT 1", String.class)
                .getSingleResult();
    }

    private void write(Column c, Object value) {
        var q = em.createNativeQuery("UPDATE " + c.table() + " SET " + c.name() + " = " + (value == null ? "NULL" : "?1")
                + " WHERE rowid = (SELECT min(rowid) FROM " + c.table() + ")");
        if (value != null) q.setParameter(1, value);
        q.executeUpdate();
    }

    private void retention(String mode) {
        em.createNativeQuery("UPDATE settings SET private_key_retention = ?1").setParameter(1, mode).executeUpdate();
    }

    private void insertPeer(String key) {
        de.chriscohnen.islandr.peer.Peer p = new de.chriscohnen.islandr.peer.Peer();
        p.id = PEER;
        p.name = PEER;
        p.publicKey = "c3RvcmVkLXNlY3JldC1wcm9iZS1wdWJsaWMta2V5LTAwMDA=";
        p.assignedIp = "10.255.254.253";
        p.privateKeyPem = key;
        p.createdAt = java.time.Instant.now();
        p.updatedAt = p.createdAt;
        p.persist();
        em.flush();
    }

    private String deviceKey() {
        return (String) em.createNativeQuery("SELECT private_key_pem FROM peers WHERE id = '" + PEER + "'").getSingleResult();
    }
}
