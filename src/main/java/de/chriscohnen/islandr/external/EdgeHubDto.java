package de.chriscohnen.islandr.external;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.List;

/** External-facade DTOs for the edge-hub endpoints (ADR-I-0001/I-0002) —
 *  separate from {@code de.chriscohnen.islandr.acl.EdgeHubDto}, which is
 *  the console-API shape; this one is the stability-committed contract, same
 *  split every other facade area (peers, users, ...) already keeps. */
public final class EdgeHubDto {

    private EdgeHubDto() {}

    /** One peer's preshared key (edge-psk-exposure) — present only for a
     *  peer that actually has one ({@code Peer.presharedKey != null}); a
     *  peer without a PSK configured is simply absent from the list, not
     *  included with a null key. */
    @RegisterForReflection
    public record PeerPsk(String peerId, String peerName, String presharedKey) {}

    @RegisterForReflection
    public record PskResponse(List<PeerPsk> peers) {}

    /** One peer in the plan: a device with its addresses, a gateway also with the networks
     *  behind it. The preshared key is not here, only
     *  whether one exists — it comes from {@code …/psks} under its own scope. */
    @RegisterForReflection
    public record PlanPeer(String id, String name, String publicKey, List<String> allowedIps,
                           boolean hasPresharedKey) {}

    @RegisterForReflection
    public record PlanEdge(String id, String name) {}

    /**
     * One decision about traffic through the edge (BR-046). The first flow that matches a new
     * connection decides; what no flow names is denied.
     *
     * @param action {@code allow} or {@code deny}
     * @param proto  {@code tcp}, {@code udp}, {@code icmp} (echo request only) or {@code any}
     * @param ports  numbers and {@code "from-to"} ranges; left out when every port is meant
     */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlanFlow(String action, int family, String src, String dst, String proto,
                           List<Object> ports, String comment) {}

    /** ADR-I-0005/I-0008, format version 2. {@code serial} rises when anything but
     *  {@code generatedAt} changes. */
    @RegisterForReflection
    public record PlanResponse(int planVersion, int serial, Instant generatedAt, PlanEdge edge,
                               List<String> networks, List<String> tunnelSubnets,
                               List<PlanPeer> peers, List<PlanFlow> flows) {

        PlanResponse issued(int serial, Instant at) {
            return new PlanResponse(planVersion, serial, at, edge, networks, tunnelSubnets, peers, flows);
        }
    }

    /** One peer's observed activity, as the edge's own {@code wg show dump}
     *  would report it — same shape {@code WgAdapter.PeerStatus} carries for
     *  the central hub's own interface, so {@code ActivityPoller#applySample}
     *  can treat either source identically (edge-status-report). */
    @RegisterForReflection
    public record PeerSample(
            @NotBlank String publicKey,
            @NotNull Instant lastHandshake,
            String endpoint,
            long rxBytes,
            long txBytes
    ) {}

    @RegisterForReflection
    public record StatusRequest(
            @Valid List<PeerSample> peers,
            // edge-status-plan-fields — all optional, an agent without a plan sends none of them
            Integer planSerial,
            Instant appliedAt,
            @jakarta.validation.constraints.Size(max = 500) String planRejected,
            @jakarta.validation.constraints.Min(0) Integer skippedPeers,
            @jakarta.validation.constraints.Size(max = 64) String agentVersion) {
        public StatusRequest(List<PeerSample> peers) { this(peers, null, null, null, null, null); }
    }

    /** {@code rejected} names every reported public key that did not belong
     *  to a peer that may reach this edge — drift or a possibly-compromised edge
     *  misreporting, see {@code EdgeExternalResource#status}. Empty in the
     *  ordinary case. */
    @RegisterForReflection
    public record StatusResponse(int accepted, List<String> rejected) {}
}
