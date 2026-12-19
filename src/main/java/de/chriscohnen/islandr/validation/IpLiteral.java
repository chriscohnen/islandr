package de.chriscohnen.islandr.validation;

import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * Strict IP-literal checks. {@code InetAddress.getByName} on its own accepts a host name and goes
 * to DNS for it, so it cannot be the gate for text that ends up in an nftables rule: nft would
 * resolve the name too, and anything it does not parse is a line of the ruleset the sender wrote.
 * Everything here accepts a literal and nothing else, with no lookup.
 */
public final class IpLiteral {

    private IpLiteral() {}

    private static final String OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])";
    private static final java.util.regex.Pattern V4 =
            java.util.regex.Pattern.compile("^" + OCTET + "(\\." + OCTET + "){3}$");
    private static final java.util.regex.Pattern V6_CHARS = java.util.regex.Pattern.compile("^[0-9A-Fa-f:.]{2,45}$");
    private static final java.util.regex.Pattern PREFIX = java.util.regex.Pattern.compile("^[0-9]{1,3}$");

    public static boolean isV4(String s) {
        return s != null && V4.matcher(s).matches();
    }

    public static boolean isV6(String s) {
        if (s == null || s.indexOf(':') < 0 || !V6_CHARS.matcher(s).matches()) return false;
        try {
            // Only hex digits, colons and dots reach here, so this parses and never resolves.
            InetAddress a = InetAddress.getByName(s);
            return a instanceof Inet6Address || s.contains(".");
        } catch (java.net.UnknownHostException | RuntimeException e) {
            return false;
        }
    }

    /** A dotted-quad IPv4 or an IPv6 address, nothing else (no host name, no zone, no whitespace). */
    public static boolean isIp(String s) {
        return isV4(s) || isV6(s);
    }

    /** {@code <literal>/<prefix>} with the prefix inside the family's range. */
    public static boolean isCidr(String s) {
        if (s == null) return false;
        int slash = s.indexOf('/');
        if (slash <= 0 || slash != s.lastIndexOf('/')) return false;
        String host = s.substring(0, slash);
        String prefix = s.substring(slash + 1);
        if (!PREFIX.matcher(prefix).matches()) return false;
        int p = Integer.parseInt(prefix);
        if (isV4(host)) return p <= 32;
        if (isV6(host)) return p <= 128;
        return false;
    }
}
