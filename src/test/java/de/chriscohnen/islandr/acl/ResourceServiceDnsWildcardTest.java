package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.dns.DnsQueryHandler;
import de.chriscohnen.islandr.settings.Settings;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * dns-wildcard-resource: a resource that also answers {@code *.<name>}, so a reverse proxy
 * on one host (Caddy issuing {@code keycloak.host.lab.example}) needs no entry per app.
 * Exactly one label below the name, like a wildcard certificate.
 */
@QuarkusTest
class ResourceServiceDnsWildcardTest {

    private static final String ZONE = "islandr.internal";

    @Inject ResourceService resources;
    @Inject DnsQueryHandler handler;

    @BeforeEach
    @AfterEach
    @Transactional
    void resetResolver() {
        Settings s = Settings.findById(Settings.SINGLETON_ID);
        s.dnsResolverEnabled = false;
        s.dnsResolverZone = null;
        s.dnsResolveAllResourcesAndPeers = false;
    }

    private Site site(String suffix, String cidr) {
        Site s = Site.createNew("WildSite-" + suffix, cidr, null);
        s.persist();
        return s;
    }

    private static ResourceDto.UpsertRequest req(String name, String ip, String dns, boolean flat,
                                                 List<String> aliases, boolean wildcard) {
        return new ResourceDto.UpsertRequest(name, ip, null, "computer", dns, flat, null, aliases, null, null, wildcard);
    }

    private void enableResolver() {
        Settings s = Settings.findById(Settings.SINGLETON_ID);
        s.dnsResolverEnabled = true;
        s.dnsResolverZone = ZONE;
    }

    private DnsQueryHandler.Resolution ask(String name) {
        return handler.resolveForAdminPreview(name);
    }

    @Test
    @Transactional
    void aFlatResourceAnswersOneLabelBelowItsName() {
        String x = UUID.randomUUID().toString().substring(0, 8);
        enableResolver();
        Site site = site(x, "10.96.0.0/24");
        resources.create(site.id, req("Host-" + x, "10.96.0.5", "host-" + x, true, null, true));

        var a = (DnsQueryHandler.Resolution.Answer) ask("keycloak.host-" + x + "." + ZONE);

        assertThat(a.ip()).isEqualTo("10.96.0.5");
        assertThat(a.fqdn()).isEqualTo("keycloak.host-" + x + "." + ZONE);
    }

    @Test
    @Transactional
    void aSiteScopedResourceAnswersOneLabelBelowItsName() {
        String x = UUID.randomUUID().toString().substring(0, 8);
        enableResolver();
        Site site = site(x, "10.97.0.0/24");
        String slug = DnsQueryHandlerAccess.slug(site);
        resources.create(site.id, req("Host-" + x, "10.97.0.5", "host-" + x, false, null, true));

        var a = (DnsQueryHandler.Resolution.Answer) ask("minio.host-" + x + "." + slug + "." + ZONE);

        assertThat(a.ip()).isEqualTo("10.97.0.5");
        assertThat(a.fqdn()).isEqualTo("minio.host-" + x + "." + slug + "." + ZONE);
    }

    @Test
    @Transactional
    void anAliasGetsTheWildcardToo() {
        String x = UUID.randomUUID().toString().substring(0, 8);
        enableResolver();
        Site site = site(x, "10.98.0.0/24");
        resources.create(site.id, req("Host-" + x, "10.98.0.5", "host-" + x, true, List.of("alt-" + x), true));

        assertThat(ask("app.alt-" + x + "." + ZONE)).isInstanceOf(DnsQueryHandler.Resolution.Answer.class);
    }

    @Test
    @Transactional
    void theResolvableNamesListShowsTheWildcardBesideTheNameAndItsAliases() {
        String x = UUID.randomUUID().toString().substring(0, 8);
        enableResolver();
        Site site = site(x, "10.95.0.0/24");
        resources.create(site.id, req("Host-" + x, "10.95.0.5", "host-" + x, true, List.of("alt-" + x), true));

        var names = handler.resolvableNames().stream().map(DnsQueryHandler.ResolvableName::fqdn).toList();

        assertThat(names).contains("host-" + x + "." + ZONE, "*.host-" + x + "." + ZONE,
                "alt-" + x + "." + ZONE, "*.alt-" + x + "." + ZONE);
        assertThat(names.indexOf("*.host-" + x + "." + ZONE)).isEqualTo(names.indexOf("host-" + x + "." + ZONE) + 1);
    }

    @Test
    @Transactional
    void withoutTheFlagNoWildcardIsListed() {
        String x = UUID.randomUUID().toString().substring(0, 8);
        enableResolver();
        Site site = site(x, "10.94.0.0/24");
        resources.create(site.id, req("Host-" + x, "10.94.0.5", "host-" + x, true, null, false));

        assertThat(handler.resolvableNames().stream().map(DnsQueryHandler.ResolvableName::fqdn))
                .doesNotContain("*.host-" + x + "." + ZONE);
    }

    @Test
    @Transactional
    void withoutTheFlagNothingBelowTheNameResolves() {
        String x = UUID.randomUUID().toString().substring(0, 8);
        enableResolver();
        Site site = site(x, "10.99.0.0/24");
        resources.create(site.id, req("Host-" + x, "10.99.0.5", "host-" + x, true, null, false));

        assertThat(ask("keycloak.host-" + x + "." + ZONE)).isInstanceOf(DnsQueryHandler.Resolution.NxDomain.class);
    }

    @Test
    @Transactional
    void onlyOneLabelDeepResolves() {
        String x = UUID.randomUUID().toString().substring(0, 8);
        enableResolver();
        Site site = site(x, "10.100.0.0/24");
        resources.create(site.id, req("Host-" + x, "10.100.0.5", "host-" + x, true, null, true));

        assertThat(ask("a.b.host-" + x + "." + ZONE)).isInstanceOf(DnsQueryHandler.Resolution.NxDomain.class);
    }

    @Test
    @Transactional
    void theNameItselfStillResolves() {
        String x = UUID.randomUUID().toString().substring(0, 8);
        enableResolver();
        Site site = site(x, "10.101.0.0/24");
        resources.create(site.id, req("Host-" + x, "10.101.0.5", "host-" + x, true, null, true));

        var a = (DnsQueryHandler.Resolution.Answer) ask("host-" + x + "." + ZONE);
        assertThat(a.ip()).isEqualTo("10.101.0.5");
    }

    @Test
    @Transactional
    void anExactNameWinsOverAWildcard() {
        String x = UUID.randomUUID().toString().substring(0, 8);
        enableResolver();
        Site wild = site(x + "w", "10.102.0.0/24");
        resources.create(wild.id, req("Host-" + x, "10.102.0.5", "host-" + x, true, null, true));
        // A resource "app" in a site whose DNS label is "host-<x>" takes the same name exactly.
        Site named = Site.createNew("host-" + x, "10.103.0.0/24", null);
        named.persist();
        resources.create(named.id, req("App-" + x, "10.103.0.9", "app", false, null, false));

        var a = (DnsQueryHandler.Resolution.Answer) ask("app.host-" + x + "." + ZONE);

        assertThat(a.ip()).isEqualTo("10.103.0.9");
    }

    @Test
    @Transactional
    void theFlagIsIgnoredWithoutADnsName_andStoredOtherwise() {
        String x = UUID.randomUUID().toString().substring(0, 8);
        Site site = site(x, "10.104.0.0/24");
        Resource none = resources.create(site.id, req("N-" + x, "10.104.0.5", null, false, null, true));
        Resource some = resources.create(site.id, req("S-" + x, "10.104.0.6", "s-" + x, false, null, true));

        assertThat(none.dnsWildcard).isFalse();
        assertThat(some.dnsWildcard).isTrue();
    }
}
