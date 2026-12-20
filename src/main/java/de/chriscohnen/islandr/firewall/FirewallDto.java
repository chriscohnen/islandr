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
            ForeignForwardCheck.Result foreignForward  // other firewalls on the forward hook
    ) {
        public static Response from(FirewallState s, boolean dryRun, ForeignForwardCheck.Result foreign) {
            return new Response(s.lastStatus, s.ruleCount,
                    s.lastAttemptAt, s.lastOkAt, s.rulesetText, s.stderrText, dryRun, foreign);
        }
    }

    private FirewallDto() {}
}
