package de.chriscohnen.islandr.firewall;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import de.chriscohnen.islandr.audit.AuditService;
import de.chriscohnen.islandr.settings.SettingsService;
import de.chriscohnen.islandr.webhook.WebhookDispatcher;
import de.chriscohnen.islandr.webhook.WebhookEventType;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Notices that somebody changed {@code table inet islandr} behind Islandr's back: a rule added
 * or removed by hand, a changed policy, or the whole table gone after {@code nft flush ruleset}.
 *
 * <p>The text Islandr hands to nft and the text nft prints are not comparable, so the reference
 * is what the kernel itself reports right after an apply. It lives in memory: every start
 * applies the ruleset and takes a new one.
 *
 * <p>Reported once per change, never corrected (BR-042): the hand edit may be deliberate, and
 * a resync is one click away. {@link RulesetService} calls both methods on its worker thread,
 * so Islandr's own apply can never look like somebody else's change.
 */
@ApplicationScoped
public class RulesetDriftCheck {

    private static final Logger LOG = Logger.getLogger(RulesetDriftCheck.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ACTOR = "system:firewall_drift";
    private static final String TARGET = "Firewall:ruleset";

    /** Differ after every apply, or with every packet, while the rules are the same. */
    private static final Set<String> VOLATILE = Set.of("handle", "packets", "bytes");

    private static final String RULE = "rule";
    /** What {@link RuleBuilder} creates in the table. */
    private static final Set<String> OWN_CHAINS = Set.of("forward", "postrouting");

    static final String UNCHANGED = "unchanged";
    public static final String CHANGED = "changed";
    /** Nothing to compare: no right to read the kernel ruleset, an older proxy, or nothing applied yet. */
    static final String UNCHECKED = "unchecked";
    /** Firewall writes are paused; whatever is in the kernel is the admin's own business. */
    static final String PAUSED = "paused";

    /**
     * @param rulesAdded   with {@code rulesMissing} 0 as well when only a chain or the order changed
     * @param foreign      chains, sets, ... in the table that Islandr did not create, as "chain name".
     *                     An apply does not remove them.
     */
    public record Result(String state, Instant checkedAt, boolean tableMissing, int rulesAdded, int rulesMissing,
                         List<String> foreign) {
        static Result of(String state) {
            return new Result(state, Instant.now(), false, 0, 0, List.of());
        }
    }

    /**
     * Islandr's table as nft lists it, without what changes by itself.
     *
     * @param own     the table, Islandr's chains and every rule, in order; empty when there is no such table
     * @param foreign everything else in the table
     */
    record Table(String nftVersion, List<String> own, List<String> foreign) {}

    /** What is different from the reference. Equal differences are the same news. */
    private record Diff(List<String> added, List<String> missing, List<String> foreign, boolean reordered) {
        static Diff between(Table reference, Table now) {
            List<String> added = notIn(reference.own(), now.own());
            List<String> missing = notIn(now.own(), reference.own());
            return new Diff(added, missing, now.foreign(),
                    added.isEmpty() && missing.isEmpty() && !now.own().equals(reference.own()));
        }

        boolean none() {
            return added.isEmpty() && missing.isEmpty() && foreign.isEmpty() && !reordered;
        }

        /** The entries of {@code list} that are not in {@code other}; duplicates count. */
        private static List<String> notIn(List<String> other, List<String> list) {
            List<String> rest = new ArrayList<>(list);
            other.forEach(rest::remove);
            return rest;
        }
    }

    @Inject SettingsService settings;
    @Inject AuditService audit;
    @Inject WebhookDispatcher webhooks;

    // Written on the firewall worker only; last is read by requests.
    private Table reference;
    private Diff reported;
    private volatile Result last = new Result(UNCHECKED, null, false, 0, 0, List.of());

    public Result last() {
        return last;
    }

    /**
     * Right after a successful apply: Islandr's chains look the way they should. Never throws —
     * a report that fails must not turn a good apply into a failed one; the next check repeats it.
     */
    void remember(Optional<String> kernel) {
        Table before = reference;
        Table now = kernel.map(RulesetDriftCheck::read).orElse(null);
        reference = now;
        try {
            if (paused()) reference = before; // nothing was applied
            compare(now);
        } catch (RuntimeException e) {
            LOG.warnf("firewall drift check failed after an apply: %s", e.getMessage());
        }
    }

    /** Compares the kernel with the reference and reports a change it has not reported yet. */
    void check(Optional<String> kernel) {
        compare(kernel.map(RulesetDriftCheck::read).orElse(null));
    }

    private void compare(Table now) {
        if (paused()) {
            last = Result.of(PAUSED);
            return;
        }
        if (now == null || reference == null) {
            last = Result.of(UNCHECKED);
            return;
        }
        // Another nft version may print the same rules differently: start over with its output.
        if (reported == null && !now.nftVersion().equals(reference.nftVersion())) reference = now;

        Diff diff = Diff.between(reference, now);
        if (diff.none()) {
            reported = null;
            last = Result.of(UNCHANGED);
            return;
        }
        last = new Result(CHANGED, Instant.now(), now.own().isEmpty(),
                rules(diff.added()), rules(diff.missing()), diff.foreign());
        if (diff.equals(reported)) return;
        report(last);
        reported = diff;
    }

    private void report(Result change) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("tableMissing", change.tableMissing());
        detail.put("rulesAdded", change.rulesAdded());
        detail.put("rulesMissing", change.rulesMissing());
        detail.put("foreign", change.foreign());
        QuarkusTransaction.requiringNew().run(() -> audit.logEvent(ACTOR, "firewall.drift", TARGET, detail));
        webhooks.publish(WebhookEventType.FIREWALL_DRIFT, ACTOR, TARGET, detail);
        LOG.warnf("the firewall table 'inet islandr' was changed outside Islandr: %s", detail);
    }

    private boolean paused() {
        return settings.get().firewallDryRun;
    }

    private static int rules(List<String> items) {
        return (int) items.stream().filter(i -> i.startsWith(RULE)).count();
    }

    /** Null when this is not the output of {@code nft -j list ruleset}. */
    static Table read(String json) {
        JsonNode items;
        try {
            items = MAPPER.readTree(json).path("nftables");
        } catch (JacksonException e) {
            return null;
        }
        if (!items.isArray()) return null;
        String version = "";
        List<String> own = new ArrayList<>();
        List<String> foreign = new ArrayList<>();
        for (JsonNode item : items) {
            for (Map.Entry<String, JsonNode> e : item.properties()) {
                String kind = e.getKey();
                JsonNode object = e.getValue();
                if ("metainfo".equals(kind)) version = object.path("version").asText("");
                String table = object.path("table".equals(kind) ? "name" : "table").asText();
                if (!"inet".equals(object.path("family").asText()) || !"islandr".equals(table)) continue;
                strip(object);
                String name = object.path("name").asText();
                if (RULE.equals(kind) || "table".equals(kind) || "chain".equals(kind) && OWN_CHAINS.contains(name)) {
                    own.add(kind + object);
                } else {
                    foreign.add(kind + " " + name);
                }
            }
        }
        return new Table(version, List.copyOf(own), List.copyOf(foreign));
    }

    private static void strip(JsonNode node) {
        if (node instanceof ObjectNode o) o.remove(VOLATILE);
        if (node instanceof ObjectNode || node instanceof ArrayNode) node.forEach(RulesetDriftCheck::strip);
    }
}
