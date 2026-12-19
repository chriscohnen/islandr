package de.chriscohnen.islandr.firewall;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A command that writes more than a pipe buffer must still return (a big `nft -j list ruleset`). */
class RealNftablesAdapterOutputTest {

    @Test
    void outputLargerThanThePipeBufferIsCollectedWithoutBlocking() throws Exception {
        var r = RealNftablesAdapter.execute(List.of("sh", "-c", "head -c 300000 /dev/zero | tr '\\0' 'x'"));
        assertEquals(0, r.exitCode());
        assertEquals(300000, r.stdout().length());
    }

    @Test
    void stderrIsCollectedSeparately() throws Exception {
        var r = RealNftablesAdapter.execute(List.of("sh", "-c", "echo oops >&2; exit 3"));
        assertEquals(3, r.exitCode());
        assertEquals("oops\n", r.stderr());
    }
}
