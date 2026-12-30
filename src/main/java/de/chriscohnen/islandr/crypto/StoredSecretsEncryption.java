package de.chriscohnen.islandr.crypto;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * Encrypts what an earlier start without {@code ISLANDR_ENCRYPTION_KEY} left readable in the
 * database (BR-057).
 *
 * <p>Every secret is encrypted when it is saved, if there is a key at that moment. A key added to a
 * running hub therefore reached only what was saved afterwards: the bucket's secret key had to be
 * typed in again, and the backup key could be reached only by replacing it, which older backups do
 * not survive. This closes the gap at the next start. Readers accept both forms, so nothing depends
 * on when it runs, and once done it finds nothing to do.
 */
@ApplicationScoped
public class StoredSecretsEncryption {

    private static final Logger LOG = Logger.getLogger(StoredSecretsEncryption.class);

    record Column(String table, String name) {}

    /** Every column that is encrypted on save. {@code StoredSecretsEncryptionTest} fails when the schema gains one. */
    static final List<Column> COLUMNS = List.of(
            new Column("backup_config", "access_key"),
            new Column("backup_config", "secret_key"),
            new Column("backup_config", "backup_key"),
            new Column("settings", "tls_key_pem"),
            new Column("settings", "pending_key_pem"),
            new Column("settings", "acme_account_key_pem"),
            new Column("settings", "acme_dns_api_token"),
            new Column("settings", "google_ws_service_account_json"),
            new Column("oidc_providers", "cert_key_pem"),
            new Column("oidc_providers", "next_cert_key_pem"));

    /** Device keys follow the setting: "plaintext" is the admin's choice, "encrypted" promises that none is readable. */
    private static final Column DEVICE_KEYS = new Column("peers", "private_key_pem");

    @Inject EntityManager em;
    @Inject EncryptionService encryption;

    void onStart(@Observes @Priority(2) StartupEvent event) {
        encryptReadable();
    }

    /**
     * All or nothing, and never a reason for the hub not to start: whatever goes wrong, the values
     * stay as they were and stay usable.
     *
     * @return how many values were encrypted
     */
    public int encryptReadable() {
        if (!encryption.isConfigured()) return 0;
        try {
            int n = QuarkusTransaction.requiringNew().call(() -> {
                int done = 0;
                for (Column c : COLUMNS) done += encrypt(c);
                if ("encrypted".equals(retention())) done += encrypt(DEVICE_KEYS);
                return done;
            });
            if (n > 0) LOG.infof("Encrypted %d stored secret(s) that were still readable in the database.", n);
            return n;
        } catch (RuntimeException e) {
            LOG.errorf(e, "Stored secrets could not be encrypted and stay as they are. "
                    + "Check that ISLANDR_ENCRYPTION_KEY is 32 bytes, base64-encoded.");
            return 0;
        }
    }

    private int encrypt(Column c) {
        List<?> rows = em.createNativeQuery("SELECT rowid, " + c.name() + " FROM " + c.table()
                + " WHERE " + c.name() + " <> ''").getResultList();
        int n = 0;
        for (Object row : rows) {
            Object[] r = (Object[]) row;
            String value = (String) r[1];
            if (encryption.isEncrypted(value)) continue;
            String sealed = encryption.encrypt(value);
            // The readable value is about to be overwritten: only by one that opens again.
            if (!value.equals(encryption.decrypt(sealed))) throw new IllegalStateException("not readable after encryption: " + c);
            n += em.createNativeQuery("UPDATE " + c.table() + " SET " + c.name() + " = ?1 WHERE rowid = ?2")
                    .setParameter(1, sealed).setParameter(2, r[0]).executeUpdate();
        }
        return n;
    }

    private Object retention() {
        return em.createNativeQuery("SELECT private_key_retention FROM settings").getResultStream().findFirst().orElse(null);
    }
}
