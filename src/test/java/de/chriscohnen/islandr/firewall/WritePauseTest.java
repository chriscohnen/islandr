package de.chriscohnen.islandr.firewall;

import de.chriscohnen.islandr.settings.Settings;
import de.chriscohnen.islandr.settings.SettingsService;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** "Paused" may only be said where the switch really holds firewall writes back. */
class WritePauseTest {

    private static boolean active(boolean switchedOn, NftablesAdapter adapter) {
        WritePause pause = new WritePause();
        pause.settings = new SettingsService() {
            @Override
            public Settings get() {
                Settings s = new Settings();
                s.firewallDryRun = switchedOn;
                return s;
            }
        };
        pause.adapter = adapter;
        return pause.active();
    }

    @Test
    void nativeInstall_followsTheSwitch() {
        NftablesAdapter adapter = new DryRunNftablesAdapter(new MockNftablesAdapter(), null);
        assertThat(active(true, adapter)).isTrue();
        assertThat(active(false, adapter)).isFalse();
    }

    @Test
    void behindTheHostProxy_rulesAreAppliedEitherWay_soNothingIsPaused() {
        NftablesAdapter adapter = new SocketNftablesAdapter(null, Path.of("ruleset.nft"));
        assertThat(active(true, adapter)).isFalse();
        assertThat(active(false, adapter)).isFalse();
    }
}
