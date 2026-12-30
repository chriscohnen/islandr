package de.chriscohnen.islandr.firewall;

import de.chriscohnen.islandr.settings.SettingsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Whether firewall writes are held back right now — the setting, where it has an effect.
 * Whoever tells the admin "paused" or skips work because of it asks here, not the setting.
 */
@ApplicationScoped
public class WritePause {

    @Inject SettingsService settings;
    @Inject NftablesAdapter adapter;

    public boolean active() {
        return settings.get().firewallDryRun && supported();
    }

    /** False in container installs: the host proxy applies every change, so there is nothing to offer. */
    public boolean supported() {
        return adapter.honoursPause();
    }
}
