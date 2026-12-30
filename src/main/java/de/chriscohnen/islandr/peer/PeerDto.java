package de.chriscohnen.islandr.peer;

import de.chriscohnen.islandr.validation.ValidIpAddress;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;

public final class PeerDto {

    /** Public peer state. Never includes the private key — see [docs/prd.md] F-03. */
    public record Response(
            String id,
            String userId,
            String name,
            String publicKey,
            String assignedIp,
            String assignedIpv6,
            boolean enabled,
            Instant lastSeenAt,
            String lastSeenEndpoint,
            String connectionStatus,    // "CONNECTED" | "STALE" | "DISCONNECTED" — see PeerConnectionStatus
            long totalRxBytes,
            long totalTxBytes,
            Instant createdAt,
            Instant updatedAt,
            String type,                // "client" | "site"
            String siteAllowedCidrs,    // null for client peers
            String deviceType,          // laptop | desktop | mobile | tablet | server | other | null
            boolean hasPresharedKey,    // true when a PSK is stored for this peer
            // Null = never rotated since creation (issue #46).
            Instant keyRotatedAt,
            Instant pskRotatedAt,
            Integer mtu,                // null = no per-peer override; use global setting
            Integer persistentKeepalive,// null = no per-peer override; 0 = off; else interval (s)
            boolean includeDns,         // false = never write the DNS line for this peer
            Double lat,                 // site peers only — physical location of the gateway device
            Double lng,
            String locationLabel,
            Instant validUntil,         // null = never expires (issue #10/#47)
            String enabledSource,       // "manual" | "schedule" | null (never toggled by either)
            // Set once the owning user asks, from "My access", to remove this
            // device — null = no such request. The row still exists; an
            // admin's real DELETE is what actually removes it. Lets the admin
            // peer list flag which peers are waiting on that.
            Instant deletionRequestedAt,
            // peer-roadwarrior-badge: currently traveling with its owner,
            // often on untrusted networks — owner-set, purely informational,
            // orthogonal to deviceType.
            boolean isRoadwarrior,
            // myaccess-peer-dns-name-display: this peer's full, already-
            // slugified DNS name (DnsQueryHandler#peerDnsFqdns) — null when
            // the resolver is disabled, never the raw peer.name (which may
            // carry spaces/special characters the DNS label strips). Callers
            // that don't need it (most of them — only "Mein Zugang" shows
            // it) go through from(Peer) and get null, same as before this
            // field existed.
            String dnsFqdn,
            // myaccess-share-status-indicator: number of this peer's own
            // currently-live PeerSelfShare rows — lets "Mein Zugang" show a
            // "N freigegeben" pill per device without opening the share
            // dialog. 0 for every caller but listMine(), via from(Peer) or
            // from(Peer, dnsFqdn), same no-behaviour-change-by-default shape
            // as dnsFqdn above.
            long activeShareCount,
            // peer-hub-assignment (ADR-I-0003): which hub this peer dials in
            // at — null = the central hub. Immutable after creation; see
            // Peer.edgeHubId for why.
            String edgeHubId,
            // portal-shows-device-hub: display name of that edge hub, so the
            // portal can say where a device dials in without resolving the id
            // itself — it cannot, because GET /peers/mine/edge-options only
            // lists edges the user can still reach, and an admin may well
            // have assigned a peer to one they cannot. null for a peer at the
            // central hub, and null for every caller that doesn't need it
            // (only "Mein Zugang" shows it), same shape as dnsFqdn above.
            String edgeHubName,
            // peers-list-at-a-glance: start of the current connected stretch,
            // so a list can show a duration instead of a bare timestamp. null
            // when unknown — see Peer.connectedSince.
            java.time.Instant connectedSince,
            // myaccess-stale-config-hint: the hub would put networks into this device's
            // configuration that the one it was handed lacks. Set by listMine() only.
            boolean configStale
    ) {
        public Response withConfigStale(boolean stale) {
            return new Response(id, userId, name, publicKey, assignedIp, assignedIpv6, enabled, lastSeenAt,
                    lastSeenEndpoint, connectionStatus, totalRxBytes, totalTxBytes, createdAt, updatedAt, type,
                    siteAllowedCidrs, deviceType, hasPresharedKey, keyRotatedAt, pskRotatedAt, mtu,
                    persistentKeepalive, includeDns, lat, lng, locationLabel, validUntil, enabledSource,
                    deletionRequestedAt, isRoadwarrior, dnsFqdn, activeShareCount, edgeHubId, edgeHubName,
                    connectedSince, stale);
        }

        public static Response from(Peer p) {
            return from(p, null, 0, null);
        }

        public static Response from(Peer p, String dnsFqdn) {
            return from(p, dnsFqdn, 0, null);
        }

        public static Response from(Peer p, String dnsFqdn, long activeShareCount) {
            return from(p, dnsFqdn, activeShareCount, null);
        }

        public static Response from(Peer p, String dnsFqdn, long activeShareCount, String edgeHubName) {
            return new Response(
                    p.id, p.userId, p.name, p.publicKey, p.assignedIp, p.assignedIpv6,
                    p.enabled, p.lastSeenAt, p.lastSeenEndpoint,
                    p.connectionStatus(Instant.now()).name(),
                    p.totalRxBytes, p.totalTxBytes, p.createdAt, p.updatedAt,
                    p.type, p.siteAllowedCidrs, p.deviceType,
                    p.presharedKey != null && !p.presharedKey.isBlank(),
                    p.keyRotatedAt, p.pskRotatedAt,
                    p.mtu, p.persistentKeepalive, p.includeDns,
                    p.lat, p.lng, p.locationLabel,
                    p.validUntil, p.enabledSource, p.deletionRequestedAt,
                    p.isRoadwarrior, dnsFqdn, activeShareCount, p.edgeHubId, edgeHubName,
                    p.connectedSince, false);
        }
    }

    /**
     * Peer creation request. Three modes are derived from {@code publicKey} and
     * {@code privateKey}:
     * <ul>
     *   <li>both blank → server generates a fresh keypair (default, safest for new users)</li>
     *   <li>{@code publicKey} only → admin imports a client-generated public key; the
     *       private key never reaches the server. Reshow/.conf will be served without
     *       a PrivateKey line.</li>
     *   <li>{@code publicKey} + {@code privateKey} → admin imports both, typically when
     *       migrating from PiVPN. The two are pairing-validated server-side and the
     *       private key is stored only when retention=plaintext.</li>
     * </ul>
     * Sending {@code privateKey} without {@code publicKey} is rejected with 400.
     */
    public record CreateRequest(
            @NotBlank @Size(max = 64, message = "name must be at most 64 characters") String name,
            // At least one of the two addresses (BR-048), each checked against its subnet in the service.
            @ValidIpAddress
            String assignedIp,

            @ValidIpAddress
            String assignedIpv6,

            // Optional. Base64-encoded 32-byte WireGuard public key (44 chars incl. '=' padding).
            @Pattern(regexp = "^$|^[A-Za-z0-9+/]{43}=$",
                    message = "must be a 44-char Base64 WireGuard key")
            String publicKey,

            // Optional. Same format as publicKey but a private key.
            @Pattern(regexp = "^$|^[A-Za-z0-9+/]{43}=$",
                    message = "must be a 44-char Base64 WireGuard key")
            String privateKey,

            // Peer kind. Defaults to "client" on the wire when omitted.
            @Pattern(regexp = "^$|^(client|site)$",
                    message = "type must be 'client' or 'site'")
            String type,

            // Required when type='site'. Comma-separated CIDR list.
            String siteAllowedCidrs,

            // Optional cosmetic device category for client peers.
            @Pattern(regexp = "^$|^(laptop|desktop|mobile|tablet|server|other)$",
                    message = "deviceType must be one of: laptop, desktop, mobile, tablet, server, other")
            String deviceType,

            // Optional per-peer MTU override (576–65535). null = use global setting.
            @Min(576) @Max(65535) Integer mtu,

            // Whether the server generates and stores a preshared key for this peer.
            // null = the default: yes. An explicit false leaves the peer without one.
            Boolean generatePresharedKey,

            // Optional geocoding — meaningful for type='site' only (physical gateway
            // device location); ignored/cleared for client peers.
            Double lat,
            Double lng,
            String locationLabel,

            // peer-hub-assignment (ADR-I-0003): the hub this peer will dial in
            // at. Omitted/blank = the central hub. For a site gateway it also
            // decides where the networks behind it are, see Peer.edgeHubId.
            String edgeHubId
    ) {
        public boolean hasPublicKey()  { return publicKey  != null && !publicKey.isBlank(); }
        public boolean hasPrivateKey() { return privateKey != null && !privateKey.isBlank(); }

        /** Resolved type with the "client" default applied. */
        public String resolvedType() {
            return (type == null || type.isBlank()) ? "client" : type;
        }

        public boolean isSite() {
            return "site".equals(resolvedType());
        }
    }

    /**
     * The one-shot creation response. The {@code privateKey} field is the only
     * place this value ever appears server-side; it is not persisted and there is
     * no GET endpoint that returns it again.
     */
    public record CreateResponse(
            Response peer,
            String privateKey,
            String conf,
            String qrPngBase64,
            String presharedKey    // null when no PSK was generated for this peer
    ) {}

    // reason: optional, only meaningful when disabling — stored in the audit
    // log detail only (no persisted column, see #47 design notes).
    public record EnabledRequest(boolean enabled, String reason) {}

    /**
     * Mutable subset of a peer's state. Type and public key are not editable —
     * use delete + create for a key rotation. The type IS switchable — an
     * imported peer that should have been a site gateway would otherwise have to
     * be deleted and recreated, losing its activity history.
     */
    public record UpdateRequest(
            @NotBlank @Size(max = 64, message = "name must be at most 64 characters") String name,
            // Omitted (null) leaves the IPv4 address alone, "" removes it. Not the omitted-means-cleared
            // rule of the other nullable fields: a request that merely forgot it must not take a
            // device off the network. One address has to remain (BR-048).
            @ValidIpAddress
            String assignedIp,

            // Omitted or "" = no IPv6 address.
            @ValidIpAddress
            String assignedIpv6,

            // Required for site peers; rejected for client peers.
            String siteAllowedCidrs,

            @Pattern(regexp = "^$|^(laptop|desktop|mobile|tablet|server|other)$",
                    message = "deviceType must be one of: laptop, desktop, mobile, tablet, server, other")
            String deviceType,

            // peer-roadwarrior-badge: same field the owner sets via
            // self-service, editable here too so an admin can set or clear it
            // on behalf of a user.
            boolean isRoadwarrior,

            // PSK rotation action. null = leave unchanged; "rotate" = generate new PSK;
            // "remove" = clear the PSK (both sides must update their configs).
            @Pattern(regexp = "^$|^(rotate|remove)$",
                    message = "presharedKeyAction must be 'rotate', 'remove', or omitted")
            String presharedKeyAction,

            // Optional per-peer MTU override (576–65535). null = use global setting.
            @Min(576) @Max(65535) Integer mtu,

            // Optional per-peer PersistentKeepalive override (0–65535 seconds).
            // null = defer to global setting; 0 = keepalive off for this peer.
            @Min(0) @Max(65535) Integer persistentKeepalive,

            // Whether to write the global DNS line into this peer's .conf/QR, when
            // one is configured. Boolean (not boolean): a request that omits this
            // field must keep the current behaviour (true), not silently flip to
            // false via Jackson's missing-primitive default.
            Boolean includeDns,

            // Optional geocoding — meaningful for type='site' only.
            Double lat,
            Double lng,
            String locationLabel,

            // One-time terminal expiry (issue #10/#47). null = leave unchanged
            // is NOT the semantics here — omitting the field clears validUntil,
            // same as every other nullable field in this record; the frontend
            // always sends the peer's current value back unless the admin
            // explicitly changed it.
            Instant validUntil,

            // "client" | "site". null (field omitted) leaves the current type
            // alone — unlike the other nullable fields here, because a client
            // that silently became a site would drop its owning user.
            @Pattern(regexp = "^$|^(client|site)$",
                    message = "type must be 'client' or 'site'")
            String type,

            // Owning user. Omitted (null) leaves the current owner alone; ""
            // unassigns the peer; an id assigns it. Deliberately NOT the
            // omitted-means-cleared rule the other nullable fields here use:
            // RuleBuilder derives every ACL grant from peer.userId, so a
            // request that merely forgot the field must not strip a client of
            // all its access. Rejected for type='site' — a site gateway is
            // owned by the network, not by a person.
            String userId,

            // peer-hub-assignment (ADR-I-0003). Present only so the frontend
            // can send the peer back unchanged; a value that differs from the
            // stored one is refused with 409, it is not applied. Omitted
            // (null) leaves the assignment alone — deliberately NOT the
            // omitted-means-cleared rule most nullable fields here use, for
            // the same class of reason as userId above: clearing it would mean
            // "this peer now dials the central hub", which is precisely the
            // move the decision forbids, performed by forgetting a field.
            String edgeHubId
    ) {}

    /** peer-hub-move-to-edge: the target of {@code POST /peers/{id}/hub}.
     *  Only a move from the central hub to an edge exists, so this never
     *  carries null meaningfully — it is a record rather than a bare string so
     *  the request stays a JSON object like every other body here. */
    public record MoveHubRequest(String edgeHubId) {}

    /** Response shape for {@code GET /api/v1/peers/next-ip}. */
    public record NextIpResponse(String assignedIp) {}

    /** Response shape for {@code GET /api/v1/peers/next-ip6}. */
    public record NextIpv6Response(String assignedIpv6) {}

    /**
     * One peer from {@code wg show <iface> dump} that is not yet in the Islandr DB.
     * Returned by {@code GET /api/v1/peers/wg-import-preview}.
     */
    public record WgImportCandidate(
            String publicKey,
            String allowedIps,   // as reported by wg, e.g. "10.8.0.5/32"
            String assignedIp,   // the peer's own IPv4 address (the first /32); null if none
            String assignedIpv6, // the peer's own IPv6 address (the first /128); null if none
            String endpoint,     // last known endpoint IP:port, null if never connected
            // Networks routed behind this peer: every AllowedIP that is not the
            // peer's own host address. Non-null means wg is already treating this
            // as a gateway, which is what makes it a site peer rather than a
            // client — the import offers it pre-selected as such.
            String siteAllowedCidrs,
            boolean alreadyExists,
            /**
             * Whether this candidate can actually be imported. False for a peer
             * Islandr already manages, and false for one whose addresses the
             * import would refuse ({@code blockedReason}): offering an import that
             * is certain to fail validation is worse than offering none.
             */
            boolean importable,
            /** Why it cannot be imported: {@code no-address}, {@code outside-subnet},
             *  {@code no-ipv4-subnet} or {@code no-ipv6-subnet}. Null when it can, and for a peer that already exists. */
            String blockedReason,
            /** False when {@code assignedIpv6} is set but cannot be taken over, because the settings
             *  have no IPv6 subnet it lies in. The peer then comes in with its IPv4 address only. */
            boolean ipv6Importable,
            /** The same for {@code assignedIp}, on a hub without an IPv4 subnet. */
            boolean ipv4Importable
    ) {}

    /** One entry in a {@code POST /api/v1/peers/wg-import} request. */
    public record WgImportEntry(
            @NotBlank String publicKey,
            @NotBlank String name,
            // At least one of the two (BR-048); the service checks it, and that each lies in its subnet.
            @ValidIpAddress
            String assignedIp,
            @ValidIpAddress
            String assignedIpv6,
            String userId,       // optional — peer may be unassigned; ignored for type='site'
            @Pattern(regexp = "^$|^(client|site)$",
                    message = "type must be 'client' or 'site'")
            String type,         // "client" | "site", defaults to "client"
            // Required for type='site', rejected otherwise. Normally carried over
            // from what wg already reports as AllowedIPs for this peer.
            String siteAllowedCidrs
    ) {}

    /** Request body for {@code POST /api/v1/peers/wg-import}. */
    public record WgImportRequest(
            @jakarta.validation.Valid
            @jakarta.validation.constraints.NotNull
            java.util.List<WgImportEntry> peers
    ) {}

    /** Result of one imported peer. */
    public record WgImportResult(
            String publicKey,
            String status,   // "imported" | "skipped" (already exists)
            String peerId    // null when skipped
    ) {}

    /** One row of the dashboard's connection activity heatmap (#32, #77).
     *  {@code deviceType} lets the row show the same laptop/desktop/mobile/
     *  tablet/server icon PeersView.js already uses — null for a site peer
     *  (rendered with a distinct gateway icon instead) or an unset client
     *  peer. */
    public record ActivityHeatmapRow(
            String peerId,
            String name,
            String type,   // "client" | "site"
            String deviceType,  // laptop | desktop | mobile | tablet | server | other | null
            java.util.List<Integer> sampleHits,  // one entry per day in ActivityHeatmapResponse.days, same order
            java.util.List<Long> rxBytes,        // ditto — rx bytes for that day
            java.util.List<Long> txBytes,        // ditto — tx bytes for that day
            // So the frontend can tell "no activity because the site gateway
            // peer didn't exist yet" apart from "no activity because the site
            // was down" — only the latter is worth flagging (a client peer
            // going quiet is normal; a site gateway going quiet is not).
            java.time.Instant createdAt,
            // Naming is per-user and free-form (issue: several peers of the
            // same shape — "Laptop", "iPhone" — are indistinguishable in the
            // matrix without knowing who they belong to). null for a site
            // peer, which has no owning user. Denormalised here rather than
            // making the frontend fetch /users separately just to render an
            // avatar next to a name it already has.
            String userId,
            String userName
    ) {}

    /** Peers x days activity matrix. {@code days} is ascending ISO-8601 date
     *  strings (YYYY-MM-DD); each row's {@code sampleHits} aligns positionally
     *  with {@code days}. */
    public record ActivityHeatmapResponse(
            java.util.List<String> days,
            java.util.List<ActivityHeatmapRow> peers
    ) {}

    /** One peer's total traffic within a {@link TrafficRankingResponse}
     *  window (peer-traffic-ranking) — "who filled the VPS's bandwidth cap".
     *  {@code userId}/{@code userName} null for a site/gateway peer, same
     *  convention as {@link ActivityHeatmapRow}. */
    public record TrafficRankingRow(
            String peerId,
            String peerName,
            String userId,
            String userName,
            long rxBytes,
            long txBytes,
            long totalBytes
    ) {}

    /** {@code window}: "this-month" | "last-month" — always one of these two
     *  even if an invalid value was requested (falls back to "this-month").
     *  {@code fromDay}/{@code toDay} are the inclusive UTC-day bounds actually
     *  queried, ISO-8601, so the frontend can show the exact range without
     *  recomputing month boundaries itself. {@code peers} is sorted by
     *  {@code totalBytes} descending and omits any peer with zero traffic in
     *  the window — "who consumed bandwidth" has nothing to say about a peer
     *  that didn't. */
    public record TrafficRankingResponse(
            String window,
            String fromDay,
            String toDay,
            java.util.List<TrafficRankingRow> peers
    ) {}

    /** edge-home-semantics (ADR-I-0003) — every {@code EdgeHub} that holds
     *  resources this peer may reach, derived from its (owner's) effective
     *  grants. More than one entry is a real, accepted state (grants spread
     *  across sites), not an error — a consuming UI must say so rather than
     *  just picking one.
     *
     *  <p>Empty does <b>not</b> mean "dials the central hub". Where a peer
     *  dials is {@code Peer.edgeHubId}, and a peer may perfectly well dial an
     *  edge while reaching nothing there — it is then a tunnel to nowhere,
     *  which the portal refuses to create but an admin may still produce. */
    public record ReachableEdges(
            java.util.List<String> edgeHubIds,
            java.util.List<String> edgeHubNames
    ) {}

    private PeerDto() {}
}
