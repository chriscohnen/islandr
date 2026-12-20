package de.chriscohnen.islandr.firewall;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.acl.SiteExtraCidr;
import de.chriscohnen.islandr.peer.IpSubnet;
import de.chriscohnen.islandr.settings.Settings;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Notices other firewalls that can still drop what Islandr accepted.
 *
 * <p>Islandr's {@code accept} in {@code inet islandr} is not final: every
 * other base chain on the forward hook is evaluated as well, and a
 * {@code policy drop} there (ufw, Docker, iptables-nft) discards the packet
 * unless that firewall has its own allow rule. The check reads the kernel
 * ruleset ({@code nft -j list ruleset}, read-only) after each successful
 * apply and keeps the finding for the status page. It never changes anything
 * outside Islandr's table (ADR-0030).
 */
@ApplicationScoped
public class ForeignForwardCheck {

    private static final Logger LOG = Logger.getLogger(ForeignForwardCheck.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** One foreign base chain on the forward hook with {@code policy drop}. */
    public record Chain(String family, String table, String name, String kind) {}

    /**
     * @param checked false when the ruleset could not be read (older proxy,
     *                no sudo rule for it): nothing is known, nothing is claimed
     * @param ufwHints ready-to-run commands, one per external-site range, only when ufw is present
     */
    public record Result(boolean checked, List<Chain> chains, List<String> ufwHints) {
        static final Result UNKNOWN = new Result(false, List.of(), List.of());
        static final Result NONE = new Result(true, List.of(), List.of());
    }

    @Inject NftablesAdapter adapter;
    @Inject WanInterface wan;
    @ConfigProperty(name = "islandr.wg.interface") String wgInterface;

    private volatile Result last = Result.UNKNOWN;

    /** The result of the last {@link #refresh()}; unknown before the first apply. */
    public Result last() {
        return last;
    }

    /** Reads the kernel ruleset and evaluates it. Never throws. */
    public Result refresh() {
        Result r;
        try {
            Optional<String> json = adapter.listRuleset();
            r = json.map(this::evaluate).orElse(Result.UNKNOWN);
        } catch (RuntimeException e) {
            LOG.debugf("foreign forward check skipped: %s", e.getMessage());
            r = Result.UNKNOWN;
        }
        if (!r.chains().isEmpty() && !r.equals(last)) {
            LOG.warnf("other firewall chains on the forward hook can drop traffic Islandr accepts: %s", r.chains());
        }
        last = r;
        return r;
    }

    Result evaluate(String json) {
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (Exception e) {
            return Result.UNKNOWN;
        }
        JsonNode items = root.path("nftables");
        if (!items.isArray()) return Result.UNKNOWN;

        boolean ufw = false;
        boolean docker = false;
        Map<String, List<JsonNode>> rules = new HashMap<>();
        for (JsonNode item : items) {
            JsonNode r = item.path("rule");
            if (r.isMissingNode()) continue;
            rules.computeIfAbsent(key(r.path("family").asText(), r.path("table").asText(), r.path("chain").asText()),
                    k -> new ArrayList<>()).add(r);
        }
        Tunnel tunnel = tunnel();
        List<Chain> drops = new ArrayList<>();
        for (JsonNode item : items) {
            JsonNode c = item.path("chain");
            if (c.isMissingNode()) continue;
            String name = c.path("name").asText("");
            if (name.startsWith("ufw-")) ufw = true;
            if (name.startsWith("DOCKER")) docker = true;
            if (!"forward".equals(c.path("hook").asText())) continue;
            if (!"drop".equals(c.path("policy").asText())) continue;
            String family = c.path("family").asText();
            String table = c.path("table").asText();
            if ("islandr".equals(table) && "inet".equals(family)) continue;
            // No IPv6 tunnel network: nothing of ours travels over an ip6 chain.
            if ("ip6".equals(family) && tunnel.v6 == null) continue;
            if (allows(family, table, name, rules, tunnel, new HashSet<>(), 0, false)) continue;
            drops.add(new Chain(family, table, name, ""));
        }
        if (drops.isEmpty()) return Result.NONE;

        String kind = ufw ? "ufw" : docker ? "docker" : "other";
        List<Chain> chains = drops.stream()
                .map(d -> new Chain(d.family(), d.table(), d.name(), kind)).toList();
        return new Result(true, chains, ufw ? ufwHints() : List.of());
    }

    /** The tunnel networks and interfaces an allow rule has to cover; null where none is configured. */
    private record Tunnel(IpSubnet v4, IpSubnet v6, String wg, String wan) {}

    private Tunnel tunnel() {
        Settings s = Settings.findById(Settings.SINGLETON_ID);
        return new Tunnel(s == null ? null : subnet(s.wgSubnet), s == null ? null : subnet(s.wgSubnet6),
                wgInterface, wan.current());
    }

    private static IpSubnet subnet(String cidr) {
        if (cidr == null || cidr.isBlank()) return null;
        try {
            return IpSubnet.parse(cidr);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String key(String family, String table, String chain) {
        return family + "|" + table + "|" + chain;
    }

    private static final int MAX_JUMP_DEPTH = 6;

    /**
     * True when a base chain with {@code policy drop} has, itself or in a chain it jumps to,
     * an accept rule for everything Islandr's tunnel sends out: from the WireGuard interface,
     * to the uplink (or anywhere), from the tunnel network (or any source) — and nothing else
     * narrows it (ports, destinations, connection state). Anything not understood counts as
     * narrowing, so the warning stays rather than vanishing on a guess.
     */
    private boolean allows(String family, String table, String chain, Map<String, List<JsonNode>> rules,
                           Tunnel t, Set<String> seen, int depth, boolean fromTunnel) {
        String k = key(family, table, chain);
        if (depth > MAX_JUMP_DEPTH || !seen.add(k)) return false;
        for (JsonNode rule : rules.getOrDefault(k, List.of())) {
            String iif = null;
            String oif = null;
            boolean narrowed = false;
            boolean accept = false;
            String jump = null;
            for (JsonNode e : rule.path("expr")) {
                if (e.has("accept")) {
                    accept = true;
                } else if (e.has("jump") || e.has("goto")) {
                    jump = e.path(e.has("jump") ? "jump" : "goto").path("target").asText(null);
                } else if (e.has("match")) {
                    JsonNode m = e.path("match");
                    JsonNode left = m.path("left");
                    JsonNode right = m.path("right");
                    String op = m.path("op").asText();
                    if (!"==".equals(op)) {
                        narrowed = true;
                    } else if ("iifname".equals(left.path("meta").path("key").asText())) {
                        iif = right.asText();
                    } else if ("oifname".equals(left.path("meta").path("key").asText())) {
                        oif = right.asText();
                    } else if ("saddr".equals(left.path("payload").path("field").asText())) {
                        if (!sourceCoversTunnel(right, t)) narrowed = true;
                    } else {
                        narrowed = true;
                    }
                } else if (!e.has("counter") && !e.has("comment")) {
                    narrowed = true; // an extension match (xt), a verdict we do not read, ...
                }
            }
            if (narrowed) continue;
            // The interface a rule or an earlier jump pins the traffic to: ours, or this rule says nothing.
            if (iif != null && !iif.equals(t.wg())) continue;
            boolean pinned = fromTunnel || iif != null;
            if (oif != null && !oif.equals(t.wan())) continue;
            if (accept && pinned) return true;
            if (jump != null && allows(family, table, jump, rules, t, seen, depth + 1, pinned)) return true;
        }
        return false;
    }

    private static boolean sourceCoversTunnel(JsonNode right, Tunnel t) {
        try {
            IpSubnet src;
            if (right.isTextual()) {
                String a = right.asText();
                src = IpSubnet.parse(a + (a.contains(":") ? "/128" : "/32"));
            } else if (right.has("prefix")) {
                src = IpSubnet.parse(right.path("prefix").path("addr").asText() + "/" + right.path("prefix").path("len").asInt());
            } else {
                return false;
            }
            IpSubnet tunnel = src.isV6() ? t.v6() : t.v4();
            return tunnel != null && src.containsSubnet(tunnel);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private List<String> ufwHints() {
        String out = wan.current();
        if (out == null) return List.of();
        Set<String> cidrs = new LinkedHashSet<>();
        for (Site site : Site.<Site>list("kind", Site.KIND_EXTERNAL)) {
            if (site.cidr != null && !site.cidr.isBlank()) cidrs.add(site.cidr);
            cidrs.addAll(SiteExtraCidr.cidrsOf(site.id));
        }
        List<String> hints = new ArrayList<>();
        for (String cidr : cidrs) {
            hints.add("ufw route allow in on " + wgInterface + " out on " + out + " to " + cidr);
        }
        return hints;
    }
}
