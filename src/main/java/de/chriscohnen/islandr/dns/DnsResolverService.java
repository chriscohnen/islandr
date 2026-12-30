package de.chriscohnen.islandr.dns;

import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Opt-in resource-name DNS resolver (ADR-0023) — a hand-rolled UDP/TCP
 * listener bound to the hub's own tunnel addresses, one per family the tunnel carries
 * (BR-050: a device without IPv4 has no way to the IPv4 one). Authoritative for the managed
 * zone ({@link DnsQueryHandler}); everything else is forwarded verbatim to
 * the admin-configured upstream(s).
 *
 * <p>Started/stopped by {@link #reconcile()}, called once at boot and again
 * after every settings save ({@code SettingsResource}) — there is no CDI
 * event bus in this codebase yet for a cleaner "settings changed" hook, so
 * this is the simplest wiring that keeps the running state in sync with
 * {@code Settings.dnsResolverEnabled} without polling.
 *
 * <p>Binding port 53 needs {@code CAP_NET_BIND_SERVICE} under the unprivileged
 * process model (ADR-0011) — this was not part of that ADR's sudoers scope.
 * A bind failure is logged with the fix and leaves the resolver not running;
 * it never crashes the app or blocks unrelated settings saves.
 */
@ApplicationScoped
public class DnsResolverService {

    private static final Logger LOG = Logger.getLogger(DnsResolverService.class);

    private static final int UDP_BUFFER_SIZE = 512;
    private static final int UPSTREAM_BUFFER_SIZE = 4096;
    private static final int UPSTREAM_TIMEOUT_MS = 3000;
    private static final int TCP_QUERY_TIMEOUT_MS = 5000;
    private static final int ANSWER_TTL_SECONDS = 30;

    @Inject DnsQueryHandler queryHandler;
    @Inject DnsQueryStats stats;

    @ConfigProperty(name = "islandr.dns.port", defaultValue = "53")
    int port;

    /** One bound address. {@code tcp} is null when only the UDP half could be bound. */
    private record Listener(DatagramSocket udp, ServerSocket tcp) {
        boolean tcpBound() {
            return tcp != null && !tcp.isClosed() && tcp.isBound();
        }

        void close() {
            udp.close();
            if (tcp == null) return;
            try {
                tcp.close();
            } catch (IOException ignored) {
                // closing an already-broken socket — nothing to act on
            }
        }
    }

    /** What is bound right now, by address. Changed only by {@link #reconcile} and {@link #onShutdown}. */
    private final Map<String, Listener> listeners = new ConcurrentHashMap<>();

    // One persistent UDP socket per upstream, reused across every forwarded
    // query instead of opening and closing a fresh one each time (real
    // socket()/close() syscall overhead at actual query volume — issue
    // dns-resolver-forward-socket-reuse). Lives for the service's lifetime,
    // independent of the main listener's own start/stop cycle (reconcile()
    // can toggle that on every settings save; reopening upstream sockets on
    // every toggle would defeat the point). Closed only in onShutdown().
    private final Map<String, DatagramSocket> upstreamSockets = new ConcurrentHashMap<>();

    // One lock per upstream, guarding the same send-then-receive pair
    // queryUpstream() always did — a ReentrantLock, not `synchronized` on the
    // socket. Introduced on JDK 21, where a virtual thread blocked inside a
    // synchronized block stayed pinned to its carrier OS thread (JEP 444):
    // receive() can block for up to UPSTREAM_TIMEOUT_MS on a slow or lost
    // upstream reply, and on a single-vCPU hub the one carrier was held for
    // that long, stalling every other query, local ones included. JDK 24
    // removed that pinning (JEP 491) and Islandr runs on 25, so `synchronized`
    // would be fine again today. The lock stays: it costs nothing, says what
    // it guards, and does not depend on which JDK the binary was built with.
    private final Map<String, ReentrantLock> upstreamLocks = new ConcurrentHashMap<>();

    void onStart(@Observes StartupEvent ev) {
        reconcile();
    }

    /** True while the UDP listener is actually bound on at least one address —
     *  distinct from {@code Settings.dnsResolverEnabled}, which can be true while
     *  this is false (bind failed, e.g. missing {@code CAP_NET_BIND_SERVICE}; see
     *  {@link #start}). The System → DNS status page shows both. */
    public boolean isRunning() {
        return !listeners.isEmpty();
    }

    /** Whether queries to this address are answered. */
    public boolean isListeningOn(String address) {
        return listeners.containsKey(address);
    }

    /** True while the TCP listener is actually bound wherever the UDP one is —
     *  distinct from {@link #isRunning}, since the UDP half can be up while this
     *  one failed (the port already held by another process, e.g. Pi-hole) or was
     *  never attempted (not running at all). The regression test (dns-tcp-spin)
     *  asserts this instead of reaching into the field, which keeps it honest
     *  about using the same signal the status page does. */
    public boolean isTcpRunning() {
        return isRunning() && listeners.values().stream().allMatch(Listener::tcpBound);
    }

    /** Whether a TCP socket object is retained at all — distinct from {@link
     *  #isTcpRunning}, which also demands it be bound. The production bug
     *  (dns-tcp-spin) was exactly the gap between these two: a kept-but-
     *  unbound socket, non-null yet never serving. Package-private; the
     *  regression test is the only caller. */
    boolean hasTcpSocket() {
        return listeners.values().stream().anyMatch(l -> l.tcp() != null);
    }

    @PreDestroy
    synchronized void onShutdown() {
        List.copyOf(listeners.keySet()).forEach(this::stop);
        for (DatagramSocket sock : upstreamSockets.values()) sock.close();
        upstreamSockets.clear();
        upstreamLocks.clear();
    }

    /** Binds and releases addresses to match the settings: the hub's tunnel addresses while the
     *  resolver is enabled, none otherwise. What is bound already is not touched, so adding an
     *  IPv6 subnet does not interrupt IPv4 devices.
     *
     *  <p>An address that is no longer wanted is released only once every wanted one is bound.
     *  Changing the subnet in the settings comes before changing the interface, and until the
     *  new address exists there, the old one is the only one that answers. */
    public synchronized void reconcile() {
        DnsQueryHandler.ResolverConfig cfg;
        try {
            cfg = queryHandler.currentConfig();
        } catch (RuntimeException e) {
            // Settings row not seeded yet (fresh DB mid-migration) — nothing to do.
            return;
        }
        List<String> wanted = cfg.enabled() ? cfg.listenAddresses() : List.of();
        for (String address : wanted) {
            if (!listeners.containsKey(address)) start(address);
        }
        if (!listeners.keySet().containsAll(wanted)) return;
        for (String address : List.copyOf(listeners.keySet())) {
            if (!wanted.contains(address)) stop(address);
        }
    }

    private void start(String bindIp) {
        InetSocketAddress addr = new InetSocketAddress(bindIp, port);

        DatagramSocket udp;
        try {
            udp = new DatagramSocket(null);
            udp.setReuseAddress(true);
            udp.bind(addr);
        } catch (IOException e) {
            LOG.warnf("dns resolver: could not bind UDP %s port %d (%s). If %d is a privileged port, " +
                    "grant CAP_NET_BIND_SERVICE to the islandr process (systemd: " +
                    "AmbientCapabilities=CAP_NET_BIND_SERVICE) or set islandr.dns.port to an " +
                    "unprivileged port and forward it externally. Otherwise check that the WireGuard " +
                    "interface has this address. The resolver does not answer there until " +
                    "this is fixed and the setting is saved again.", bindIp, port, e.getMessage(), port);
            return;
        }

        ServerSocket tcp = null;
        try {
            ServerSocket candidate = new ServerSocket();
            try {
                candidate.setReuseAddress(true);
                candidate.bind(addr);
                tcp = candidate;
            } catch (IOException e) {
                candidate.close(); // never hand an unbound socket to tcpLoop
                throw e;
            }
        } catch (IOException e) {
            LOG.warnf("dns resolver: could not bind TCP %s port %d (%s) — continuing UDP-only. " +
                    "This resolver's own answers are always small, so TCP fallback (RFC 1035's " +
                    "truncated-response path) is a completeness nicety here, not a functional gap.",
                    bindIp, port, e.getMessage());
        }

        Listener listener = new Listener(udp, tcp);
        listeners.put(bindIp, listener);
        Thread.ofVirtual().name("dns-resolver-udp").start(() -> udpLoop(listener.udp()));
        if (tcp != null) {
            Thread.ofVirtual().name("dns-resolver-tcp").start(() -> tcpLoop(listener.tcp()));
        }
        LOG.infof("dns resolver: listening on %s port %d (udp%s)",
                bindIp, port, tcp != null ? "+tcp" : " only — tcp bind failed, see above");
    }

    private void stop(String address) {
        Listener listener = listeners.remove(address);
        if (listener == null) return;
        listener.close();
        LOG.infof("dns resolver: stopped on %s", address);
    }

    private void udpLoop(DatagramSocket socket) {
        byte[] buf = new byte[UDP_BUFFER_SIZE];
        while (!socket.isClosed()) {
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(packet);
            } catch (IOException e) {
                if (socket.isClosed()) break;
                LOG.debugf("dns resolver: udp receive failed — %s", e.getMessage());
                pauseAfterError();
                continue;
            }
            byte[] data = Arrays.copyOf(packet.getData(), packet.getLength());
            InetAddress clientAddr = packet.getAddress();
            int clientPort = packet.getPort();
            Thread.ofVirtual().start(() -> {
                byte[] response = handle(data, clientAddr.getHostAddress());
                if (response == null) return;
                try {
                    socket.send(new DatagramPacket(response, response.length, clientAddr, clientPort));
                } catch (IOException e) {
                    LOG.debugf("dns resolver: udp send failed — %s", e.getMessage());
                }
            });
        }
    }

    private void tcpLoop(ServerSocket server) {
        while (!server.isClosed()) {
            Socket conn;
            try {
                conn = server.accept();
            } catch (IOException e) {
                if (server.isClosed() || !server.isBound()) break;
                LOG.debugf("dns resolver: tcp accept failed — %s", e.getMessage());
                pauseAfterError();
                continue;
            }
            Thread.ofVirtual().start(() -> handleTcp(conn));
        }
    }

    /** A listener loop must never retry a failing call at full speed: an
     *  error that persists (unbound socket, interface gone) would otherwise
     *  pin a core. */
    private static void pauseAfterError() {
        try {
            Thread.sleep(250);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // RFC 1035 §4.2.2 — TCP messages are prefixed with a 2-byte length. One
    // query per connection, matching how a stub resolver actually uses the
    // TCP fallback path (retry-over-TCP after a truncated UDP answer).
    private void handleTcp(Socket conn) {
        try (conn) {
            conn.setSoTimeout(TCP_QUERY_TIMEOUT_MS);
            var in = conn.getInputStream();
            var out = conn.getOutputStream();
            int hi = in.read();
            int lo = in.read();
            if (hi < 0 || lo < 0) return;
            int len = (hi << 8) | lo;
            byte[] data = in.readNBytes(len);
            if (data.length != len) return;
            String sourceIp = ((InetSocketAddress) conn.getRemoteSocketAddress()).getAddress().getHostAddress();
            byte[] response = handle(data, sourceIp);
            if (response == null) return;
            out.write((response.length >>> 8) & 0xff);
            out.write(response.length & 0xff);
            out.write(response);
        } catch (IOException e) {
            LOG.debugf("dns resolver: tcp connection failed — %s", e.getMessage());
        }
    }

    /** Parses, resolves (authoritative or forward), returns the bytes to send
     *  back — or {@code null} if nothing should be sent (malformed request,
     *  or a forward that got no upstream reply in time). */
    byte[] handle(byte[] query, String sourceIp) {
        DnsWireFormat.Query parsed;
        try {
            parsed = DnsWireFormat.parseQuery(query, query.length);
        } catch (IllegalArgumentException e) {
            return null; // not a shape this narrow parser understands — drop, don't guess
        }

        DnsQueryHandler.Resolution resolution;
        boolean reverse = DnsQueryHandler.isReverseName(parsed.name());
        try {
            resolution = reverse
                    ? queryHandler.resolveReverse(parsed.name(), sourceIp)
                    : queryHandler.resolve(parsed.name(), sourceIp);
        } catch (RuntimeException e) {
            LOG.warnf("dns resolver: query handling failed for '%s' — %s", parsed.name(), e.getMessage());
            return null;
        }

        if (reverse && resolution instanceof DnsQueryHandler.Resolution.Answer answer) {
            stats.recordLocal();
            return parsed.qtype() == DnsWireFormat.TYPE_PTR
                    ? DnsWireFormat.buildPtrAnswer(query, parsed, answer.fqdn(), ANSWER_TTL_SECONDS)
                    : DnsWireFormat.buildNoData(query, parsed);
        }
        if (resolution instanceof DnsQueryHandler.Resolution.Answer answer) {
            stats.recordLocal();
            if (literalAddressBytes(answer.ip()) == null && literalAddressBytes(answer.ip6()) == null) {
                return DnsWireFormat.buildError(query, parsed, DnsWireFormat.RCODE_NXDOMAIN);
            }
            // Only A and AAAA carry addresses; any other type (HTTPS, TXT, ...) for a
            // name we own is NODATA, never an A record under a foreign QTYPE.
            byte[] addressBytes = addressFor(parsed.qtype(), answer.ip(), answer.ip6());
            return addressBytes == null
                    ? DnsWireFormat.buildNoData(query, parsed)
                    : DnsWireFormat.buildAnswer(query, parsed, addressBytes, ANSWER_TTL_SECONDS);
        }
        if (resolution instanceof DnsQueryHandler.Resolution.NxDomain) {
            stats.recordLocal();
            return DnsWireFormat.buildError(query, parsed, DnsWireFormat.RCODE_NXDOMAIN);
        }
        stats.recordForwarded();
        return forward(query);
    }

    /** The address of the family the question asks for (A → 4 bytes, AAAA → 16),
     *  taken from the answer's main or IPv6 address; null when there is none. */
    static byte[] addressFor(int qtype, String ip, String ip6) {
        String s = addressStringFor(qtype, ip, ip6);
        return s == null ? null : literalAddressBytes(s);
    }

    /** Same choice as {@link #addressFor}, as the literal; null when the family has no address. */
    static String addressStringFor(int qtype, String ip, String ip6) {
        if (qtype != DnsWireFormat.TYPE_A && qtype != DnsWireFormat.TYPE_AAAA) return null;
        int want = qtype == DnsWireFormat.TYPE_AAAA ? 16 : 4;
        for (String candidate : new String[] {ip, ip6}) {
            byte[] b = candidate == null ? null : literalAddressBytes(candidate);
            if (b != null && b.length == want) return candidate;
        }
        return null;
    }

    /** Null in, null out: {@code getByName(null)} would answer with the loopback address. */
    private static byte[] literalAddressBytes(String ip) {
        if (ip == null) return null;
        try {
            return InetAddress.getByName(ip).getAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** Forwards the raw query to the configured upstream(s) in order, returns
     *  the first reply byte-for-byte — never parsed, see {@link DnsWireFormat}'s
     *  class doc. {@code null} if every upstream times out or none are
     *  configured; the querying client's own resolver then retries or gives
     *  up on its own, same as talking to any unreachable resolver directly. */
    private byte[] forward(byte[] query) {
        List<String> upstreams = queryHandler.currentConfig().upstreams();
        for (String upstream : upstreams) {
            try {
                return queryUpstream(upstream, query);
            } catch (IOException e) {
                LOG.debugf("dns resolver: upstream %s failed — %s", upstream, e.getMessage());
            }
        }
        return null;
    }

    /** Sends {@code query} to {@code upstream} on the pooled, reused socket
     *  for that upstream and returns its reply — the shared core of
     *  {@link #forward} and {@link #queryUpstreamForPreview}, which used to
     *  each open and close their own fresh socket per call.
     *
     *  <p>Access is serialized per upstream (a {@link ReentrantLock}, not
     *  {@code synchronized} — see {@link #upstreamLocks}): send-then-receive
     *  on a shared, unconnected socket has no query-ID correlation in this
     *  protocol (see this class's own doc — queries are relayed byte-for-
     *  byte, never parsed), so only one request may be in flight on a given
     *  socket at a time. Concurrent forwards to *different* upstreams are
     *  unaffected — each gets its own socket and lock. */
    private byte[] queryUpstream(String upstream, byte[] query) throws IOException {
        DatagramSocket sock = upstreamSocket(upstream);
        ReentrantLock lock = upstreamLocks.computeIfAbsent(upstream, k -> new ReentrantLock());
        lock.lock();
        try {
            sock.send(new DatagramPacket(query, query.length, InetAddress.getByName(upstream), 53));
            byte[] buf = new byte[UPSTREAM_BUFFER_SIZE];
            DatagramPacket reply = new DatagramPacket(buf, buf.length);
            sock.receive(reply);
            return Arrays.copyOf(reply.getData(), reply.getLength());
        } finally {
            lock.unlock();
        }
    }

    /** The persistent socket for this upstream, creating it on first use —
     *  package-private so {@code DnsResolverServiceTest} can verify reuse
     *  directly without needing a real upstream to talk to. */
    DatagramSocket upstreamSocket(String upstream) throws SocketException {
        DatagramSocket existing = upstreamSockets.get(upstream);
        if (existing != null && !existing.isClosed()) return existing;
        synchronized (upstreamSockets) {
            existing = upstreamSockets.get(upstream);
            if (existing != null && !existing.isClosed()) return existing;
            DatagramSocket sock = new DatagramSocket();
            sock.setSoTimeout(UPSTREAM_TIMEOUT_MS);
            upstreamSockets.put(upstream, sock);
            return sock;
        }
    }

    /** {@code upstream} is which configured server actually answered,
     *  {@code ip} the resolved address. */
    public record UpstreamAnswer(String upstream, String ip) {}

    /** Live query against the configured upstream(s) for a name outside the
     *  managed zone — used only by the System → DNS page's admin lookup
     *  preview, so "not managed" can show an actual answer and which server
     *  provided it, not just "would be forwarded". Synthesizes its own query
     *  ({@link DnsWireFormat#buildQuery}) and parses the response
     *  ({@link DnsWireFormat#parseFirstAnswerAddress}) — the one place in this
     *  class that does either; the real listening path ({@link #forward})
     *  only ever relays a real peer's own query bytes, untouched both ways.
     *  {@code null} if no upstream answers with a usable A/AAAA record. */
    public UpstreamAnswer queryUpstreamForPreview(String name) {
        byte[] query = DnsWireFormat.buildQuery(1, name, DnsWireFormat.TYPE_A);
        for (String upstream : queryHandler.currentConfig().upstreams()) {
            try {
                byte[] data = queryUpstream(upstream, query);
                String ip = DnsWireFormat.parseFirstAnswerAddress(data);
                if (ip != null) return new UpstreamAnswer(upstream, ip);
            } catch (IOException e) {
                LOG.debugf("dns resolver: preview query to upstream %s failed — %s", upstream, e.getMessage());
            }
        }
        return null;
    }
}
