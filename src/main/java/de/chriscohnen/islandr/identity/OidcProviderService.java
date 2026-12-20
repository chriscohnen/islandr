package de.chriscohnen.islandr.identity;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

@ApplicationScoped
public class OidcProviderService {

    @Inject OidcProviderRegistry registry;

    public List<OidcProvider> listAll() {
        return OidcProvider.<OidcProvider>listAll();
    }

    public OidcProvider get(String key) {
        OidcProvider p = OidcProvider.findById(key);
        if (p == null) throw new NotFoundException("unknown OIDC provider: " + key);
        return p;
    }

    /**
     * Result of an update — the updated provider plus the list of providers
     * that the mutual-exclusion rule turned off as a side effect. The Resource
     * uses the side-effect list to emit one audit row per affected provider,
     * so an admin can see "Microsoft was disabled because Google was enabled"
     * instead of an unexplained gap.
     */
    public record UpdateResult(OidcProvider provider, List<String> deactivatedOthers) {}

    @Transactional
    public UpdateResult update(String key, OidcProviderDto.UpdateRequest req, String actor) {
        OidcProvider p = get(key);

        if (req.clientId() != null) p.clientId = blankToNull(req.clientId());
        if (req.tenantId() != null) p.tenantId = blankToNull(req.tenantId());
        if (req.allowedDomains() != null) p.allowedDomains = normaliseDomains(req.allowedDomains());

        // Treat empty/blank clientSecret as "no change". Real rotation = send a value.
        if (req.clientSecret() != null && !req.clientSecret().isBlank()) {
            // Issue #81: the Entra secrets table shows Value and Secret ID side
            // by side and only the Value is ever shown again, so pasting the ID
            // is the most common setup mistake there is. A Secret ID is a UUID
            // and a secret Value never is, so it can be refused before anything
            // is stored — and before a network call could blame another field.
            if (p.isMicrosoft() && MicrosoftConfigCheck.looksLikeSecretId(req.clientSecret())) {
                throw new BadRequestException(
                        "this looks like the Secret ID, not the secret Value — Entra shows both side by side, "
                                + "and Islandr needs the Value (visible only once, right after you create the secret)");
            }
            p.clientSecret = req.clientSecret();
        }

        if (p.isMicrosoft()) {
            if (req.syncAccountStatus() != null) p.syncAccountStatus = req.syncAccountStatus();
            if (req.syncIntervalMinutes() != null) p.syncIntervalMinutes = req.syncIntervalMinutes();
        }

        List<String> deactivated = List.of();
        if (req.enabled() != null) {
            if (req.enabled()) {
                requireEnableable(p);
                // Mutual exclusion: at most one OIDC provider may be active at a
                // time, across MS365/Google *and* every custom provider (issue
                // #69). Frontend confirms the swap with the user before sending
                // the request.
                deactivated = registry.deactivateAllExcept(p.providerKey, actor);
            }
            p.enabled = req.enabled();
        }

        p.updatedAt = Instant.now();
        p.updatedBy = actor;
        return new UpdateResult(p, deactivated);
    }

    private static void requireEnableable(OidcProvider p) {
        if (p.clientId == null || p.clientId.isBlank()) {
            throw new BadRequestException("clientId is required to enable " + p.providerKey);
        }
        if (!ClientAuth.hasCredential(p)) {
            throw new BadRequestException(ClientAuth.usesCertificate(p)
                    ? "a certificate is required to enable " + p.providerKey
                    : "clientSecret is required to enable " + p.providerKey);
        }
        if (p.isMicrosoft() && (p.tenantId == null || p.tenantId.isBlank())) {
            throw new BadRequestException("tenantId is required to enable microsoft (single-tenant)");
        }
    }

    /**
     * Lowercased, trimmed, deduplicated CSV. Empty string → null.
     */
    static String normaliseDomains(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.split(",");
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        for (String s : parts) {
            String trimmed = s.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) set.add(trimmed);
        }
        return set.isEmpty() ? null : String.join(",", set);
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }
}
