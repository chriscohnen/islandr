package de.chriscohnen.islandr.settings;

import de.chriscohnen.islandr.peer.IpSubnet;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;

/**
 * Suggestions for the two network values an admin otherwise has to invent:
 * the VPN subnet of a new install and the split-tunnel supernet. Pure IPv4
 * arithmetic on private (RFC 1918) space; partner networks outside it never
 * shape a suggestion.
 */
public final class SubnetSuggester {

    /** The three private blocks, in the order they win a tie. */
    private static final long[][] PRIVATE_BLOCKS = {
            {ip(10, 0, 0, 0), 8},
            {ip(172, 16, 0, 0), 12},
            {ip(192, 168, 0, 0), 16},
    };

    /** Ranges that routers, home networks and other VPNs hand out by default;
     *  a VPN subnet there collides the moment someone connects from such a network. */
    private static final long[][] COMMON_RANGES = {
            {ip(10, 0, 0, 0), 16},
            {ip(10, 1, 0, 0), 16},
            {ip(10, 8, 0, 0), 16},
            {ip(10, 10, 0, 0), 16},
            {ip(10, 100, 0, 0), 16},
            {ip(10, 255, 0, 0), 16},
    };

    /** Narrowest prefix a "narrow" supernet suggestion may have; tighter leaves no room to grow. */
    private static final int NARROW_LIMIT = 16;

    private SubnetSuggester() {}

    /** Result of {@link #supernets}: both are null when no internal network exists;
     *  {@code narrow} is also null when it would equal {@code wide}. */
    public record Supernets(String wide, String narrow) {}

    /**
     * Supernet suggestions for the internal networks among {@code cidrs}: the whole private
     * block that holds most of them (wide) and the tightest network around the ones in that
     * block, no tighter than a /16 (narrow). Non-private and IPv6 entries are ignored.
     */
    public static Supernets supernets(List<String> cidrs) {
        List<long[]> inBlock = null;
        int bestBlock = -1;
        for (int b = 0; b < PRIVATE_BLOCKS.length; b++) {
            List<long[]> hits = new ArrayList<>();
            for (String cidr : cidrs) {
                long[] net = parse(cidr);
                if (net != null && within(PRIVATE_BLOCKS[b], net)) hits.add(net);
            }
            if (!hits.isEmpty() && (inBlock == null || hits.size() > inBlock.size())) {
                inBlock = hits;
                bestBlock = b;
            }
        }
        if (inBlock == null) return new Supernets(null, null);

        long[] block = PRIVATE_BLOCKS[bestBlock];
        String wide = format(block[0], (int) block[1]);

        int prefix = NARROW_LIMIT;
        long base = inBlock.get(0)[0];
        for (long[] net : inBlock) {
            prefix = Math.min(prefix, (int) net[1]);
            while (prefix > block[1] && (net[0] & mask(prefix)) != (base & mask(prefix))) prefix--;
        }
        prefix = Math.max(prefix, (int) block[1]);
        String narrow = format(base & mask(prefix), prefix);
        return new Supernets(wide, narrow.equals(wide) ? null : narrow);
    }

    /**
     * A random VPN subnet of the given size inside 10.0.0.0/8, clear of {@code taken} and of
     * the default ranges. Different seeds give different subnets, so installs do not all
     * share one. Empty when nothing fits.
     */
    public static Optional<String> randomSubnet(int prefix, List<String> taken, long seed) {
        if (prefix < 16 || prefix > 24) return Optional.empty();
        List<long[]> avoid = new ArrayList<>();
        for (String cidr : taken) {
            long[] net = parse(cidr);
            if (net != null) avoid.add(net);
        }
        long size = 1L << (32 - prefix);
        long slots = (1L << (32 - 8)) / size;
        Random random = new Random(seed);
        for (int attempt = 0; attempt < 500; attempt++) {
            long candidate = ip(10, 0, 0, 0) + (long) (random.nextDouble() * slots) * size;
            long[] net = {candidate, prefix};
            boolean clear = true;
            for (long[] range : COMMON_RANGES) clear &= !overlaps(range, net);
            for (long[] range : avoid) clear &= !overlaps(range, net);
            if (clear) return Optional.of(format(candidate, prefix));
        }
        return Optional.empty();
    }

    /** Peers that fit: every address except network, broadcast and the hub's own. */
    public static long capacity(int prefix) {
        return Math.max(0, (1L << (32 - prefix)) - 3);
    }

    /** First address of a subnet written with its prefix: the hub's interface address. */
    public static String hubAddress(String cidr) {
        return IpSubnet.parse(cidr).networkAddress() + "/" + IpSubnet.parse(cidr).prefix();
    }

    private static long[] parse(String cidr) {
        if (cidr == null) return null;
        try {
            IpSubnet subnet = IpSubnet.parse(cidr.trim());
            if (subnet.isV6()) return null;
            String[] octets = cidr.trim().substring(0, cidr.trim().indexOf('/')).split("\\.");
            long address = ip(Integer.parseInt(octets[0]), Integer.parseInt(octets[1]),
                    Integer.parseInt(octets[2]), Integer.parseInt(octets[3]));
            return new long[]{address & mask(subnet.prefix()), subnet.prefix()};
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean within(long[] outer, long[] inner) {
        return inner[1] >= outer[1] && (inner[0] & mask((int) outer[1])) == outer[0];
    }

    private static boolean overlaps(long[] a, long[] b) {
        return within(a, b) || within(b, a);
    }

    private static long mask(int prefix) {
        return prefix == 0 ? 0 : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
    }

    private static long ip(int a, int b, int c, int d) {
        return ((long) a << 24) | ((long) b << 16) | ((long) c << 8) | d;
    }

    private static String format(long address, int prefix) {
        return ((address >> 24) & 255) + "." + ((address >> 16) & 255) + "."
                + ((address >> 8) & 255) + "." + (address & 255) + "/" + prefix;
    }
}
