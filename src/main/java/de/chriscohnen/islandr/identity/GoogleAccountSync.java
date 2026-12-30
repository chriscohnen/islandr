package de.chriscohnen.islandr.identity;

import de.chriscohnen.islandr.crypto.EncryptionService;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.user.GoogleWorkspaceClient;
import de.chriscohnen.islandr.user.GoogleWorkspaceClient.WorkspaceUser;
import de.chriscohnen.islandr.user.User;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The comparison with Google Workspace (google-auto-disable): reads the directory with the service
 * account the import uses. The rules are in {@link AccountSync}; special to Google:
 * <ul>
 *   <li><b>Only "suspended" and "archived" count.</b> An account that is not in the directory may
 *       have a new address or belong to another domain, so that user is left alone and counted.</li>
 *   <li><b>Accounts are matched by e-mail address.</b> A sign-in with Google updates it here.</li>
 *   <li><b>Imported users are compared too</b>, although they are not linked before their first
 *       sign-in: a device an admin set up for them works without one. Someone with a password here
 *       has an account of their own and is left alone until they sign in with Google.</li>
 * </ul>
 */
@ApplicationScoped
public class GoogleAccountSync extends AccountSync<GoogleAccountSync.Access> {

    @Inject GoogleWorkspaceClient google;
    @Inject EncryptionService encryption;

    /** The import's access as it is stored, so possibly encrypted. */
    protected record Access(String serviceAccountJson, String impersonationEmail) {}

    @Override protected String provider() { return OidcProvider.GOOGLE; }
    @Override protected String providerName() { return "Google"; }
    @Override protected String via() { return "google-sync"; }

    @Override
    protected Access accessTo(OidcProvider p) {
        Settings s = Settings.findById(Settings.SINGLETON_ID);
        if (s == null || isBlank(s.googleWsServiceAccountJson) || isBlank(s.googleWsImpersonationEmail)) return null;
        return new Access(s.googleWsServiceAccountJson, s.googleWsImpersonationEmail);
    }

    @Override
    protected List<Candidate> candidates() {
        return User.<User>list("enabled = true and oidcCustomProviderId is null"
                        + " and (oidcProvider = ?1 or (oidcProvider is null and passwordHash is null))", OidcProvider.GOOGLE)
                .stream().map(u -> new Candidate(u.id, u.email, null, u.oidcProvider != null)).toList();
    }

    @Override
    protected List<Verdict> ask(Access access, List<Candidate> candidates) throws Exception {
        String json = access.serviceAccountJson();
        List<WorkspaceUser> directory = google.listUsers(
                encryption.isEncrypted(json) ? encryption.decrypt(json) : json, access.impersonationEmail());
        // The admin account the directory was read with is in it, so an empty one is a wrong answer.
        if (directory.isEmpty()) throw new IllegalStateException("Google sent no accounts");

        Map<String, WorkspaceUser> byAddress = new HashMap<>();
        for (WorkspaceUser account : directory) {
            if (account.email() != null) byAddress.put(account.email().toLowerCase(Locale.ROOT), account);
        }
        List<Verdict> verdicts = new ArrayList<>();
        for (Candidate c : candidates) {
            WorkspaceUser account = byAddress.get(c.email().toLowerCase(Locale.ROOT));
            if (account != null) {
                verdicts.add(new Verdict(c, true, account.suspended() ? "account suspended"
                        : account.archived() ? "account archived" : null, null));
            } else if (c.linked()) {
                verdicts.add(Verdict.notFound(c));
            }
        }
        return verdicts;
    }
}
