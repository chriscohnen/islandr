package de.chriscohnen.islandr.firewall;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;

/** Writes a {@link Flow} as a rule of the forward chain. */
final class NftFlowText {

    private NftFlowText() { }

    static String of(Flow flow, String wgInterface) {
        String family = flow.v6() ? "ip6" : "ip";
        String match = String.format("    iifname \"%s\" %s saddr %s %s daddr %s%s",
                wgInterface, family, flow.src(), family, flow.dst(), protocolMatch(flow));
        String rule = match + (flow.action() == Flow.Action.ALLOW ? " accept" : " drop")
                + " comment \"" + RuleBuilder.fitComment(flow.comment()) + "\"";
        return flow.egressLabel() == null ? rule : egressLog(match, flow.egressLabel()) + "\n" + rule;
    }

    private static String protocolMatch(Flow flow) {
        return switch (flow.protocol()) {
            case ANY -> "";
            case ICMP -> flow.v6() ? " icmpv6 type echo-request" : " icmp type echo-request";
            case TCP -> portMatch("tcp", flow);
            case UDP -> portMatch("udp", flow);
        };
    }

    private static String portMatch(String transport, Flow flow) {
        // Not a bare "tcp": nft reads that as the start of a header match and rejects the whole
        // ruleset. "meta l4proto" is the protocol test.
        if (flow.ports().isEmpty()) return " meta l4proto " + transport;
        String ports = flow.ports().stream().map(Flow.PortRange::toString).collect(Collectors.joining(", "));
        return " " + transport + " dport " + (flow.ports().size() == 1 ? ports : "{ " + ports + " }");
    }

    /** Longest kernel log prefix, in bytes, without the terminating NUL. */
    private static final int LOG_PREFIX_MAX_BYTES = 127;

    /**
     * egress-audit-log: precedes an accept rule with a rate-limited log of the
     * same match, so the journal shows who reached a partner system through
     * the hub's public address ({@code journalctl -k --grep islandr-egress}).
     *
     * <p>The log is its own statement list rather than a clause in the accept
     * rule: inside one rule an exceeded {@code limit} ends the match, and the
     * packet would stop being accepted. Only a connection's first packet is
     * logged ({@code ct state new}), at most one per minute per rule.
     */
    private static String egressLog(String match, String label) {
        String prefix = fitBytes("islandr-egress " + printable(label), LOG_PREFIX_MAX_BYTES - 1) + " ";
        return match + " ct state new limit rate 1/minute log prefix \"" + prefix + "\"";
    }

    /** {@link RuleBuilder#escape} plus control characters, which a log line has no use for. */
    private static String printable(String s) {
        return RuleBuilder.escape(s).replaceAll("\\p{Cntrl}", " ");
    }

    /** Cuts to at most {@code max} UTF-8 bytes on a character boundary. */
    private static String fitBytes(String s, int max) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= max) return s;
        CharBuffer out = CharBuffer.allocate(s.length());
        StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.IGNORE)
                .onUnmappableCharacter(CodingErrorAction.IGNORE)
                .decode(ByteBuffer.wrap(bytes, 0, max), out, true);
        out.flip();
        return out.toString();
    }
}
