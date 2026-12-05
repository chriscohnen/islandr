package de.chriscohnen.islandr.acl;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** edge-online-status: online for two minutes after the last report, then stale; never if none came. */
class EdgeHubReportStateTest {

    private final Instant now = Instant.parse("2026-11-28T20:00:00Z");

    private EdgeHub hubReportedAgo(Duration ago) {
        EdgeHub h = new EdgeHub();
        h.lastSyncAt = ago == null ? null : now.minus(ago);
        return h;
    }

    @Test
    void noReport_isNever() {
        assertThat(hubReportedAgo(null).reportState(now)).isEqualTo(EdgeHub.REPORT_NEVER);
    }

    @Test
    void aReportWithinTwoMinutes_isOnline() {
        assertThat(hubReportedAgo(Duration.ofSeconds(30)).reportState(now)).isEqualTo(EdgeHub.REPORT_ONLINE);
        assertThat(hubReportedAgo(Duration.ofMinutes(2)).reportState(now)).isEqualTo(EdgeHub.REPORT_ONLINE);
    }

    @Test
    void aReportOlderThanTwoMinutes_isStale() {
        assertThat(hubReportedAgo(Duration.ofMinutes(2).plusSeconds(1)).reportState(now)).isEqualTo(EdgeHub.REPORT_STALE);
        assertThat(hubReportedAgo(Duration.ofHours(5)).reportState(now)).isEqualTo(EdgeHub.REPORT_STALE);
    }
}
