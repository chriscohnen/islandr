package de.chriscohnen.islandr.identity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * One row per OIDC provider (key = {@code microsoft} | {@code google}).
 * Both rows are seeded disabled by V5. tenant_id is only meaningful for
 * Microsoft (single-tenant). allowed_domains is a CSV — only emails in
 * one of these domains may auto-provision a user record on first login.
 *
 * <p>Stored secrets ({@link #clientSecret}) are intentionally not encrypted
 * at-rest: the host root account already has access to the SQLite file, so
 * an encryption key that lives on the same host adds ceremony without raising
 * the trust boundary. See CLAUDE.md / PRD §Identity.
 */
@Entity
@Table(name = "oidc_providers")
public class OidcProvider extends PanacheEntityBase {

    public static final String MICROSOFT = "microsoft";
    public static final String GOOGLE = "google";

    public static final String AUTH_SECRET = "secret";
    public static final String AUTH_CERTIFICATE = "certificate";

    @Id
    @Column(name = "provider_key", nullable = false, length = 32)
    public String providerKey;

    @Column(name = "enabled", nullable = false)
    public boolean enabled;

    @Column(name = "client_id", length = 255)
    public String clientId;

    @Column(name = "client_secret", length = 512)
    public String clientSecret;

    /** Required for Microsoft, ignored for Google. */
    @Column(name = "tenant_id", length = 255)
    public String tenantId;

    /** CSV of email domains permitted to auto-provision. Empty means "no one auto-provisions". */
    @Column(name = "allowed_domains", columnDefinition = "TEXT")
    public String allowedDomains;

    /** Switch off users whose account at the provider is blocked ({@link AccountSync}). Off by
     *  default: it needs a permission sign-in does not, and calls out on a timer. */
    @Column(name = "sync_account_status", nullable = false, columnDefinition = "INTEGER")
    public boolean syncAccountStatus;

    @Column(name = "sync_interval_minutes", nullable = false)
    public int syncIntervalMinutes = 5;

    @Column(name = "last_sync_at")
    public Instant lastSyncAt;

    /** {@code ok}, {@code failed} or {@code blocked} (too many accounts at once to trust). */
    @Column(name = "last_sync_status", length = 16)
    public String lastSyncStatus;

    @Column(name = "last_sync_message", length = 500)
    public String lastSyncMessage;

    @Column(name = "last_sync_disabled", nullable = false)
    public int lastSyncDisabled;

    /** Linked users the provider had no account for, so nothing is known about them. */
    @Column(name = "last_sync_not_found", nullable = false)
    public int lastSyncNotFound;

    /** Microsoft only: how the hub proves itself to Entra ID, {@code secret} or {@code certificate}. */
    @Column(name = "auth_method", nullable = false, length = 16)
    public String authMethod = AUTH_SECRET;

    /** The certificate in use and its private key (PKCS#8 PEM, {@code enc$} when an encryption key is set). */
    @Column(name = "cert_pem", columnDefinition = "TEXT")
    public String certPem;

    @Column(name = "cert_key_pem", columnDefinition = "TEXT")
    public String certKeyPem;

    @Column(name = "cert_not_after")
    public Instant certNotAfter;

    /** The replacement, prepared while the certificate in use still signs in. */
    @Column(name = "next_cert_pem", columnDefinition = "TEXT")
    public String nextCertPem;

    @Column(name = "next_cert_key_pem", columnDefinition = "TEXT")
    public String nextCertKeyPem;

    @Column(name = "next_cert_not_after")
    public Instant nextCertNotAfter;

    @Column(name = "updated_at", nullable = false)
    public Instant updatedAt;

    @Column(name = "updated_by", nullable = false, length = 255)
    public String updatedBy;

    public boolean isMicrosoft() {
        return MICROSOFT.equals(providerKey);
    }
}
