package de.chriscohnen.islandr.firewall;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.chriscohnen.islandr.acl.Site;
import de.chriscohnen.islandr.acl.SiteExtraCidr;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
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
        List<Chain> drops = new ArrayList<>();
        for (JsonNode item : items) {
            JsonNode c = item.path("chain");
            if (c.isMissingNode()) continue;
            String name = c.path("name").asText("");
            if (name.startsWith("ufw-")) ufw = true;
            if (name.startsWith("DOCKER")) docker = true;
            if (!"forward".equals(c.path("hook").asText())) continue;
            if (!"drop".equals(c.path("policy").asText())) continue;
            if ("islandr".equals(c.path("table").asText()) && "inet".equals(c.path("family").asText())) continue;
            drops.add(new Chain(c.path("family").asText(), c.path("table").asText(), name, ""));
        }
        if (drops.isEmpty()) return Result.NONE;

        String kind = ufw ? "ufw" : docker ? "docker" : "other";
        List<Chain> chains = drops.stream()
                .map(d -> new Chain(d.family(), d.table(), d.name(), kind)).toList();
        return new Result(true, chains, ufw ? ufwHints() : List.of());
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
