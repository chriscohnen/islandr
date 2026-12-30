package de.chriscohnen.islandr.firewall;

import java.util.List;

/**
 * One decision about traffic through a hub: who may, or may not, reach what.
 *
 * <p>Flows come in an ordered list. The first one that matches a new connection decides, and what
 * no flow names is denied. {@link RuleBuilder} derives them from the grants, for the nftables ruleset
 * of this hub and for the plan of an edge hub, so there is one place that says who reaches what.
 *
 * @param src         an address, or a network for a grant that belongs to a whole site
 * @param dst         an address, or a network for a grant on a whole site; same family as {@code src}
 * @param ports       empty: every port of the protocol
 * @param comment     why the flow exists, for people; may be longer than nftables accepts
 * @param egressLabel whose access to an external site is logged, or null for no log
 */
public record Flow(Action action, String src, String dst, Protocol protocol, List<PortRange> ports,
            String comment, String egressLabel) {

    public enum Action { ALLOW, DENY }

    public enum Protocol {
        /** Whatever protocol, ICMP included. */
        ANY,
        TCP,
        UDP,
        /** Echo request only, ICMPv6 for an IPv6 flow. */
        ICMP;

        /** Null for anything but the two keywords a port row may carry. */
        static Protocol ofTransport(String transport) {
            return switch (transport == null ? "" : transport) {
                case "tcp" -> TCP;
                case "udp" -> UDP;
                default -> null;
            };
        }
    }

    /** One port ({@code to} is null) or a range, both ends included. */
    public record PortRange(int from, Integer to) {
        @Override
        public String toString() {
            return to == null ? String.valueOf(from) : from + "-" + to;
        }
    }

    public Flow {
        ports = List.copyOf(ports);
    }

    public boolean v6() {
        return src.contains(":");
    }
}
