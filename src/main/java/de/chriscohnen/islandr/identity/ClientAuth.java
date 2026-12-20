package de.chriscohnen.islandr.identity;

import de.chriscohnen.islandr.crypto.EncryptionService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * How the hub proves itself to the identity provider's token endpoint: the form fields that
 * stand for "this is the app". A client secret goes as {@code client_secret}; a Microsoft
 * certificate goes as a signed {@code client_assertion}. The three places that call Microsoft
 * ({@code OidcLoginService}, {@code MicrosoftConfigCheck}, {@code EntraAccountSync}) ask here
 * instead of putting the secret in the form themselves, so which method is in use is decided once.
 */
@ApplicationScoped
public class ClientAuth {

    static final String ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

    @Inject EncryptionService encryption;

    /** True when the provider has something to sign in with, by its chosen method. */
    public static boolean hasCredential(OidcProvider p) {
        return usesCertificate(p) ? p.certPem != null : p.clientSecret != null && !p.clientSecret.isBlank();
    }

    public static boolean usesCertificate(OidcProvider p) {
        return p.isMicrosoft() && OidcProvider.AUTH_CERTIFICATE.equals(p.authMethod) && p.certPem != null;
    }

    /**
     * @param audience the token endpoint the request goes to; the assertion is valid for it only
     * @throws IllegalStateException when the certificate cannot sign (key unreadable); the message
     *         carries no key material
     */
    public Map<String, String> fields(OidcProvider p, String audience) {
        Map<String, String> out = new LinkedHashMap<>();
        if (usesCertificate(p)) {
            out.putAll(assertion(p.clientId == null ? "" : p.clientId.trim(), audience, p.certPem, p.certKeyPem));
        } else {
            out.put("client_secret", p.clientSecret);
        }
        return out;
    }

    /** For a provider known only by its resolved view: Microsoft looks its method up, the rest use the secret. */
    public Map<String, String> fields(ResolvedOidcProvider p, String audience) {
        if (p.isMicrosoft()) {
            OidcProvider row = OidcProvider.findById(OidcProvider.MICROSOFT);
            if (row != null && usesCertificate(row)) return fields(row, audience);
        }
        return Map.of("client_secret", p.clientSecret());
    }

    /** Whether a resolved provider can sign in: a secret, or for Microsoft a certificate in use. */
    public boolean hasCredential(ResolvedOidcProvider p) {
        if (p.isMicrosoft()) {
            OidcProvider row = OidcProvider.findById(OidcProvider.MICROSOFT);
            if (row != null && usesCertificate(row)) return true;
        }
        return p.clientSecret() != null;
    }

    /** Fields signed with the certificate in use whatever the chosen method, to check it before switching to it. */
    public Map<String, String> fieldsForActive(OidcProvider p, String audience) {
        if (p.certPem == null) throw new IllegalStateException("there is no certificate to sign with");
        return assertion(p.clientId == null ? "" : p.clientId.trim(), audience, p.certPem, p.certKeyPem);
    }

    /** Fields signed with the replacement certificate, for checking it before the switch. */
    public Map<String, String> fieldsForNext(OidcProvider p, String audience) {
        if (p.nextCertPem == null) throw new IllegalStateException("no replacement certificate is prepared");
        return assertion(p.clientId == null ? "" : p.clientId.trim(), audience, p.nextCertPem, p.nextCertKeyPem);
    }

    private Map<String, String> assertion(String clientId, String audience, String certPem, String storedKey) {
        String keyPem = encryption.isEncrypted(storedKey) ? encryption.decrypt(storedKey) : storedKey;
        try {
            return Map.of(
                    "client_assertion_type", ASSERTION_TYPE,
                    "client_assertion", ClientAssertion.create(clientId, audience, certPem, keyPem, Instant.now()));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("the sign-in certificate cannot be used: " + e.getMessage());
        }
    }
}
