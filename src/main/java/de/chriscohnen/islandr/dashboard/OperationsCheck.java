package de.chriscohnen.islandr.dashboard;

import de.chriscohnen.islandr.acl.EdgeHub;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.backup.BackupService;
import de.chriscohnen.islandr.firewall.FirewallState;
import de.chriscohnen.islandr.firewall.RulesetDriftCheck;
import de.chriscohnen.islandr.firewall.WritePause;
import de.chriscohnen.islandr.identity.OidcProvider;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.proxy.EnforcementStatus;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.tls.TlsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What in the running hub needs a look (ux-dashboard-operations). Only conditions that are
 * never normal: a laptop that is not connected is not one of them. Where the hub cannot know,
 * it says nothing, and where one cause explains many symptoms, it names the cause.
 */
@ApplicationScoped
public class OperationsCheck {

    static final int CERTIFICATE_DAYS = 30;
    /** ACME renews by itself and tries once a day; before this many failed days it is no news. */
    static final int ACME_RETRY_DAYS = 3;
    /** The scheduler looks every minute, so a slot this old has been missed. */
    static final Duration BACKUP_GRACE = Duration.ofHours(1);

    /**
     * @param kind  what it is; the console has the sentence and the link for it
     * @param name  what it is about (networks, edge hub), null when the kind says it all
     * @param peer  the gateway's name for {@code gateway_offline}
     * @param since last sign of life or last success, null when there never was one
     * @param until end of validity, for certificates
     */
    public record Item(String kind, String name, String peer, Instant since, Instant until) {}

    /** @param checked the areas that apply to this hub and were looked at */
    public record Result(List<String> checked, List<Item> items) {}

    @Inject EnforcementStatus enforcement;
    @Inject RulesetDriftCheck drift;
    @Inject WritePause pause;
    @Inject BackupService backups;
    @Inject TlsService tls;
    @ConfigProperty(name = "islandr.acme.renewal-window-days") int acmeRenewalDays;

    public Result run(Instant now) {
        List<String> checked = new ArrayList<>();
        List<Item> items = new ArrayList<>();
        Settings settings = Settings.findById(Settings.SINGLETON_ID);
        boolean hubReachable = enforcement.state() != EnforcementStatus.State.UNAVAILABLE;

        firewall(hubReachable, checked, items);
        gatewaysAndEdges(now, settings, hubReachable, checked, items);
        backup(now, checked, items);
        certificates(now, settings, checked, items);
        return new Result(checked, items);
    }

    private void firewall(boolean hubReachable, List<String> checked, List<Item> items) {
        if (pause.active()) return; // paused on purpose; the setup list says so
        checked.add("firewall");
        if (!hubReachable) {
            items.add(new Item("enforcement_unavailable", null, null, null, null));
            return;
        }
        FirewallState state = FirewallState.get();
        if (FirewallState.FAILED.equals(state.lastStatus)) {
            items.add(new Item("firewall_failed", null, null, state.lastOkAt, null));
        }
        if (RulesetDriftCheck.CHANGED.equals(drift.last().state())) {
            items.add(new Item("firewall_drift", null, null, null, null));
        }
    }

    private void gatewaysAndEdges(Instant now, Settings settings, boolean hubReachable,
                                  List<String> checked, List<Item> items) {
        Map<String, EdgeHub> edges = new HashMap<>();
        for (EdgeHub e : EdgeHub.<EdgeHub>list("order by name")) {
            edges.put(e.id, e);
            // Never reported: this edge runs without an agent, which is a way to run one.
            if (e.lastSyncAt == null) continue;
            // Switched off means not offered any more (BR-047); what still dials in there depends on it.
            if (!e.enabled && Peer.count("edgeHubId = ?1 and enabled = true", e.id) == 0) continue;
            if (!checked.contains("edges")) checked.add("edges");
            if (EdgeHub.REPORT_STALE.equals(e.reportState(now))) {
                items.add(new Item("edge_stale", e.name, null, e.lastSyncAt, null));
            }
        }

        Map<String, List<String>> networks = new LinkedHashMap<>();
        for (Site s : Site.<Site>list("gatewayPeerId is not null order by name")) {
            Peer gateway = Peer.findById(s.gatewayPeerId);
            // The network is listed at an edge, its gateway still at the central hub: whether it dials here
            // or there nobody has said, so nothing is claimed. Once the gateway is moved too, it is checked.
            if (s.edgeHubId != null && gateway != null && gateway.edgeHubId == null) continue;
            networks.computeIfAbsent(s.gatewayPeerId, k -> new ArrayList<>()).add(s.name);
        }
        networks.forEach((peerId, names) -> {
            Peer gateway = Peer.findById(peerId);
            if (gateway == null || !gateway.enabled) return;
            // Its handshakes are seen by the hub it dials: the central one, or an edge that reports.
            EdgeHub edge = gateway.edgeHubId == null ? null : edges.get(gateway.edgeHubId);
            boolean known = edge == null ? hubReachable : EdgeHub.REPORT_ONLINE.equals(edge.reportState(now));
            if (!known) return;
            Instant seen = gateway.lastSeenAt;
            int keepalive = gateway.persistentKeepalive != null ? gateway.persistentKeepalive
                    : settings != null ? settings.wgPersistentKeepalive : 0;
            if (keepalive == 0 && seen != null) return; // silent whenever nothing is sent, by design
            if (!checked.contains("gateways")) checked.add("gateways");
            // A keepalive brings a handshake once the old one is over two minutes old.
            Duration silence = Duration.ofSeconds(keepalive).plusMinutes(3);
            if (silence.compareTo(DashboardResource.TOPOLOGY_LIVE_WINDOW) < 0) silence = DashboardResource.TOPOLOGY_LIVE_WINDOW;
            if (seen == null || seen.isBefore(now.minus(silence))) {
                items.add(new Item("gateway_offline", String.join(", ", names), gateway.name, seen, null));
            }
        });
    }

    private void backup(Instant now, List<String> checked, List<Item> items) {
        BackupService.ScheduleHealth health = backups.scheduleHealth(now, BACKUP_GRACE);
        if (health == null) return;
        checked.add("backup");
        if (health.overdue()) {
            items.add(new Item("backup_overdue", null, null, health.lastRunAt(), null));
        } else if (health.lastRunFailed()) {
            items.add(new Item("backup_failed", null, null, health.lastRunAt(), null));
        }
    }

    private void certificates(Instant now, Settings settings, List<String> checked, List<Item> items) {
        // The modes in which Islandr holds the console's certificate itself.
        Instant console = settings == null || "none".equals(settings.tlsMode) ? null
                : tls.certificateExpiresAt(settings.tlsCertPem);
        int days = settings != null && "acme".equals(settings.tlsMode)
                ? Math.min(CERTIFICATE_DAYS, acmeRenewalDays - ACME_RETRY_DAYS) : CERTIFICATE_DAYS;
        OidcProvider ms = OidcProvider.find("providerKey", OidcProvider.MICROSOFT).firstResult();
        Instant entra = ms != null && ms.enabled && OidcProvider.AUTH_CERTIFICATE.equals(ms.authMethod)
                ? ms.certNotAfter : null;

        if (console != null || entra != null) checked.add("certificates");
        if (endsWithin(console, now, days)) items.add(new Item("console_certificate", null, null, null, console));
        if (endsWithin(entra, now, CERTIFICATE_DAYS)) items.add(new Item("entra_certificate", null, null, null, entra));
    }

    private static boolean endsWithin(Instant end, Instant now, int days) {
        return end != null && end.isBefore(now.plus(Duration.ofDays(days)));
    }
}
