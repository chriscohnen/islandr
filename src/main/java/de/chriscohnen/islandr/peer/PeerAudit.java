package de.chriscohnen.islandr.peer;

import java.util.LinkedHashMap;
import java.util.Map;

/** What an audit entry says about a peer. */
public final class PeerAudit {

    private PeerAudit() {}

    /** Name and addresses, only those the peer has (BR-048). Mutable, so the caller can add to it. */
    public static Map<String, Object> detail(String name, String assignedIp, String assignedIpv6) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        if (assignedIp != null) m.put("assignedIp", assignedIp);
        if (assignedIpv6 != null) m.put("assignedIpv6", assignedIpv6);
        return m;
    }

    public static Map<String, Object> detail(PeerDto.Response p) {
        return detail(p.name(), p.assignedIp(), p.assignedIpv6());
    }
}
