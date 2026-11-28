package de.chriscohnen.islandr.user;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "users")
public class User extends PanacheEntityBase {

    @Id
    @Column(name = "id", nullable = false, length = 36)
    public String id;

    @NotBlank
    @Column(name = "name", nullable = false)
    public String name;

    @Column(name = "nickname")
    public String nickname;

    @NotBlank
    @Email
    @Column(name = "email", nullable = false, unique = true)
    public String email;

    @Column(name = "enabled", nullable = false)
    public boolean enabled = true;

    /** Access deadline (issue #53). Null — the default — means no expiry.
     *  Deliberately separate from {@link #enabled}: that records an admin's
     *  standing decision, this records a deadline. Access needs both, so an
     *  admin extending the deadline never silently undoes a deliberate
     *  disable. */
    @Column(name = "valid_until")
    public Instant validUntil;

    @Column(name = "is_admin", nullable = false)
    public boolean isAdmin = false;

    // PBKDF2 PHC string for local password login (F-01a). Null = no local password
    // (OIDC-only, or the ENV-admin path). Never serialised to any DTO.
    @Column(name = "password_hash")
    public String passwordHash;

    @Column(name = "created_at", nullable = false)
    public Instant createdAt;

    // --- Identity linkage (V5) -----------------------------------------------
    // Null for local-only users. (provider, subject) is the stable identity from
    // the IdP; email may change in the IdP and we still find the right row.
    @Column(name = "oidc_provider", length = 32)
    public String oidcProvider;

    @Column(name = "oidc_subject", length = 255)
    public String oidcSubject;

    /** Microsoft Graph object id of the linked Entra account ({@code oid} claim), kept so the
     *  account status can be looked up (entra-auto-disable). Null until the first sign-in after
     *  the sync arrived; the sync then finds the account by e-mail address and stores it. */
    @Column(name = "oidc_object_id", length = 36)
    public String oidcObjectId;

    /** Only set when {@link #oidcProvider} is {@code "custom"} — which
     *  admin-configured generic OIDC provider (issue #69) this user is
     *  linked to. Null for local/microsoft/google users. */
    @Column(name = "oidc_custom_provider_id", length = 36)
    public String oidcCustomProviderId;

    // --- Avatar cache (V5) ---------------------------------------------------
    // Bytes from MS Graph / Google picture / Gravatar. Null = no avatar known.
    @Column(name = "avatar_bytes")
    public byte[] avatarBytes;

    @Column(name = "avatar_content_type", length = 64)
    public String avatarContentType;

    @Column(name = "avatar_etag", length = 64)
    public String avatarEtag;

    @Column(name = "avatar_fetched_at")
    public Instant avatarFetchedAt;

    /** "gravatar" | "oidc" | null — see V7 migration. */
    @Column(name = "avatar_source", length = 16)
    public String avatarSource;

    /** "de" | "en" | null. Set from OIDC locale claim on first login; updated by user preference. */
    @Column(name = "preferred_locale", length = 8)
    public String preferredLocale;

    /**
     * Whether this user may hold access at {@code now} — enabled by an admin
     * <em>and</em> inside their access window (issue #53).
     *
     * <p>The single question every gate should ask: local login, OIDC login,
     * every authenticated request, and self-service peer creation. Checking
     * {@code enabled} alone is what let a contractor whose peer had just
     * expired create a fresh, unlimited one from the portal.
     */
    public boolean accessAllowedAt(Instant now) {
        return enabled && (validUntil == null || validUntil.isAfter(now));
    }

    /** True when a deadline was set and has passed. */
    public boolean isExpiredAt(Instant now) {
        return validUntil != null && !validUntil.isAfter(now);
    }

    public static User createNew(String name, String email) {
        User u = new User();
        u.id = UUID.randomUUID().toString();
        u.name = name;
        u.email = email;
        u.enabled = true;
        u.createdAt = Instant.now();
        return u;
    }

    public static User findByOidc(String provider, String subject) {
        return find("oidcProvider = ?1 and oidcSubject = ?2", provider, subject).firstResult();
    }

    /** As {@link #findByOidc(String, String)}, additionally scoped to one
     *  specific generic OIDC provider (issue #69) — "custom" alone isn't
     *  unique, two different customer IdPs could plausibly issue the same
     *  {@code sub} value. */
    public static User findByOidc(String provider, String subject, String customProviderId) {
        return find("oidcProvider = ?1 and oidcSubject = ?2 and oidcCustomProviderId = ?3",
                provider, subject, customProviderId).firstResult();
    }
}

