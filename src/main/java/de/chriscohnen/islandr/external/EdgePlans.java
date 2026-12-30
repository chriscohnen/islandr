package de.chriscohnen.islandr.external;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.chriscohnen.islandr.acl.EdgeHub;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.firewall.Flow;
import de.chriscohnen.islandr.firewall.RuleBuilder;
import de.chriscohnen.islandr.peer.IpSubnet;
import de.chriscohnen.islandr.peer.Peer;
import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.validation.IpLiteral;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Puts together what one edge hub is to serve (BR-046). Who reaches what comes from
 * {@link RuleBuilder}, the same derivation the central hub's own ruleset is written from.
 *
 * <p>A plan never contradicts itself: every address it names lies in {@code networks} or
 * {@code tunnelSubnets}. Whoever reads it may refuse one that does as a whole, and a single odd
 * entry would then hold back every later change, withdrawals included.
 */
@ApplicationScoped
class EdgePlans {

    /** 2 brought {@code flows}. Raise it when a reader that ignores the change would do harm. */
    static final int VERSION = 2;

    @Inject RuleBuilder rules;
    @Inject ObjectMapper json;

    /** The plan as it stands, without a serial and a time: those come with {@code PlanResponse.issued}. */
    EdgeHubDto.PlanResponse of(EdgeHub edge) {
        List<Peer> dialIns = Peer.<Peer>list("edgeHubId = ?1 and enabled = true", edge.id).stream()
                .sorted(Comparator.comparing(p -> p.id)).toList();

        TreeSet<String> networks = new TreeSet<>();
        for (Site site : Site.<Site>list("edgeHubId", edge.id)) networks.addAll(canonical(site.allCidrs().stream()));
        List<EdgeHubDto.PlanPeer> peers = new ArrayList<>();
        List<String> addresses = new ArrayList<>();
        for (Peer p : dialIns) {
            List<String> own = addressesOf(p);
            List<String> behind = networksBehind(p);
            addresses.addAll(own);
            networks.addAll(behind);
            peers.add(new EdgeHubDto.PlanPeer(p.id, p.name, p.publicKey,
                    Stream.concat(own.stream(), behind.stream()).toList(),
                    p.presharedKey != null && !p.presharedKey.isBlank()));
        }
        List<String> tunnelSubnets = tunnelSubnets(addresses);

        List<IpSubnet> targets = networks.stream().map(IpSubnet::parse).toList();
        List<IpSubnet> sources = Stream.concat(targets.stream(), tunnelSubnets.stream().map(IpSubnet::parse)).toList();
        List<EdgeHubDto.PlanFlow> flows = stableOrder(rules.flowsAtEdge(edge.id)).stream()
                // A target outside the networks here has no way through this edge.
                .filter(f -> within(f.dst(), targets) && within(f.src(), sources))
                .map(EdgePlans::planFlow).toList();
        return new EdgeHubDto.PlanResponse(VERSION, 0, null, new EdgeHubDto.PlanEdge(edge.id, edge.name),
                List.copyOf(networks), tunnelSubnets, List.copyOf(peers), flows);
    }

    /**
     * Changes with the content of a plan from {@link #of}. Taken from the DTO that goes over the wire
     * on purpose: in the native image a type that is not registered for reflection can come out as
     * {@code {}}, and the serial would never rise again.
     */
    String hash(EdgeHubDto.PlanResponse plan) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(plan)));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Neighbours with the same action may change places without changing the meaning; an allow and
     * a deny may not. Sorted that far, the serial rises for a change and not for a query that
     * returned its rows in another order.
     */
    private static List<Flow> stableOrder(List<Flow> flows) {
        Comparator<Flow> byContent = Comparator.comparing(Flow::src).thenComparing(Flow::dst)
                .thenComparing(f -> f.protocol().name()).thenComparing(f -> f.ports().toString())
                .thenComparing(Flow::comment);
        List<Flow> out = new ArrayList<>(flows);
        for (int from = 0, to; from < out.size(); from = to) {
            to = from + 1;
            while (to < out.size() && out.get(to).action() == out.get(from).action()) to++;
            out.subList(from, to).sort(byContent);
        }
        return out;
    }

    private static EdgeHubDto.PlanFlow planFlow(Flow f) {
        List<Object> ports = f.ports().stream()
                .<Object>map(r -> r.to() == null ? (Object) r.from() : r.toString()).toList();
        return new EdgeHubDto.PlanFlow(f.action().name().toLowerCase(Locale.ROOT), f.v6() ? 6 : 4,
                canonical(f.src()), canonical(f.dst()), f.protocol().name().toLowerCase(Locale.ROOT),
                ports.isEmpty() ? null : ports, f.comment());
    }

    /** The VPN's own ranges, and the address of any device that got one before they were changed. */
    private static List<String> tunnelSubnets(List<String> addresses) {
        Settings s = Settings.findById(Settings.SINGLETON_ID);
        List<String> out = new ArrayList<>(s == null ? List.of() : canonical(Stream.of(s.wgSubnet, s.wgSubnet6)));
        List<IpSubnet> configured = out.stream().map(IpSubnet::parse).toList();
        addresses.stream().filter(a -> !within(a, configured)).sorted().forEach(out::add);
        return List.copyOf(out);
    }

    private static List<String> addressesOf(Peer p) {
        List<String> out = new ArrayList<>(2);
        if (p.assignedIp != null && IpLiteral.isIp(p.assignedIp)) out.add(p.assignedIp + "/32");
        if (p.assignedIpv6 != null && IpLiteral.isIp(p.assignedIpv6)) out.add(p.assignedIpv6 + "/128");
        return out;
    }

    private static List<String> networksBehind(Peer p) {
        if (!p.isSite() || p.siteAllowedCidrs == null) return List.of();
        return canonical(Stream.of(p.siteAllowedCidrs.split(",")).map(String::trim));
    }

    /** Host bits cleared, each once; what is no address range is left out. */
    private static List<String> canonical(Stream<String> cidrs) {
        return cidrs.filter(c -> c != null && IpLiteral.isCidr(c)).map(EdgePlans::canonical).distinct().toList();
    }

    private static String canonical(String addressOrNetwork) {
        return addressOrNetwork.contains("/") ? IpSubnet.parse(addressOrNetwork).networkCidr() : addressOrNetwork;
    }

    private static boolean within(String addressOrNetwork, Collection<IpSubnet> networks) {
        IpSubnet net = IpSubnet.parse(addressOrNetwork.contains("/") ? addressOrNetwork
                : addressOrNetwork + (addressOrNetwork.contains(":") ? "/128" : "/32"));
        return networks.stream().anyMatch(n -> n.containsSubnet(net));
    }
}
