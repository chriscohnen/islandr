package de.chriscohnen.islandr.firewall;

import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * rev-check-ruleset-race (F9): two recomputes at once built their snapshots side by side and
 * the older one could be applied last. They now run one after the other, snapshot included.
 */
@QuarkusTest
class RulesetServiceConcurrencyTest {

    @Inject RulesetService rulesets;
    @Inject NftablesAdapter adapter;

    private MockNftablesAdapter mock() {
        return (MockNftablesAdapter) ClientProxy.unwrap(adapter);
    }

    @AfterEach
    void reset() {
        adapter.resetForTests();
    }

    @Test
    void concurrentRecomputes_neverOverlapBetweenValidateAndApply() throws Exception {
        mock().resetForTests();
        mock().validateDelayMs = 40;
        int n = 6;
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        List<Throwable> errors = new java.util.concurrent.CopyOnWriteArrayList<>();
        for (int i = 0; i < n; i++) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    rulesets.recomputeAndApply("test:race");
                } catch (Throwable e) {
                    errors.add(e);
                }
            });
            threads.add(t);
            t.start();
        }
        go.countDown();
        for (Thread t : threads) t.join();

        assertThat(errors).isEmpty();
        assertThat(mock().applyCount).isEqualTo(n);
        assertThat(mock().maxInFlight.get())
                .as("two recomputes between validate and apply would let an older snapshot win")
                .isEqualTo(1);
    }
}
