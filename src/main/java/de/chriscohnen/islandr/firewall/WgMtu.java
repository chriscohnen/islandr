package de.chriscohnen.islandr.firewall;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The MTU of the hub's WireGuard interface, read from
 * {@code /sys/class/net/<interface>/mtu}. It sets the TCP MSS the forward chain
 * clamps to: a SYN that advertises more than the tunnel can carry makes the
 * peer's TLS handshake hang at the first full-size segment.
 *
 * <p>Read at every ruleset build, so an MTU changed in {@code wg0.conf} applies
 * with the next apply. Anything unreadable or implausible falls back to
 * {@link #FALLBACK}, WireGuard's own default.
 */
@ApplicationScoped
public class WgMtu {

    private static final Logger LOG = Logger.getLogger(WgMtu.class);

    /** WireGuard's default MTU when the interface does not say. */
    public static final int FALLBACK = 1420;

    /** IPv4 header (20) plus TCP header (20). */
    private static final int OVERHEAD_V4 = 40;
    /** IPv6 header (40) plus TCP header (20). */
    private static final int OVERHEAD_V6 = 60;

    @ConfigProperty(name = "islandr.wg.interface") String wgInterface;

    @ConfigProperty(name = "islandr.wg.sys-class-net", defaultValue = "/sys/class/net")
    String sysClassNet;

    public int current() {
        Path file = Path.of(sysClassNet, wgInterface, "mtu");
        try {
            return parse(Files.readString(file));
        } catch (IOException | RuntimeException e) {
            return FALLBACK;
        }
    }

    /** MSS for IPv4 on a tunnel of this MTU. */
    public static int mssV4(int mtu) {
        return mtu - OVERHEAD_V4;
    }

    /** MSS for IPv6 on a tunnel of this MTU. */
    public static int mssV6(int mtu) {
        return mtu - OVERHEAD_V6;
    }

    /** The MTU in the file's text, or {@link #FALLBACK} when it is not a plausible one. */
    static int parse(String text) {
        if (text == null) return FALLBACK;
        try {
            int mtu = Integer.parseInt(text.trim());
            if (mtu >= 576 && mtu <= 9000) return mtu;
            LOG.warnf("implausible MTU %d on the WireGuard interface, using %d", mtu, FALLBACK);
        } catch (NumberFormatException ignored) {
            // fall through
        }
        return FALLBACK;
    }
}
