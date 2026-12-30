package de.chriscohnen.islandr.firewall;

import java.time.Instant;

public final class FirewallDto {

    public record Response(
            String status,             // 'ok' | 'failed' | 'never'
            int ruleCount,
            Instant lastAttemptAt,
            Instant lastOkAt,
            String rulesetText,        // current authoritative ruleset, may be null
            String stderr,             // present on status='failed'
            boolean dryRun,            // true = writes paused via Settings toggle
            boolean applying,          // a change is saved but not in the kernel yet (ADR-0037)
            ForeignForwardCheck.Result foreignForward,  // other firewalls on the forward hook
            RulesetDriftCheck.Result drift  // changes to our own table made outside Islandr
    ) {
        public static Response from(FirewallState s, boolean dryRun, boolean applying,
                                    ForeignForwardCheck.Result foreign, RulesetDriftCheck.Result drift) {
            return new Response(s.lastStatus, s.ruleCount,
                    s.lastAttemptAt, s.lastOkAt, s.rulesetText, s.stderrText, dryRun, applying, foreign, drift);
        }
    }

    private FirewallDto() {}
}
