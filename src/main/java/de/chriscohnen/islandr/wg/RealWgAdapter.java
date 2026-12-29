package de.chriscohnen.islandr.wg;

import org.jboss.logging.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * {@link WgAdapter} backed by the {@code wg} CLI.
 *
 * <p>Notes for callers:
 * <ul>
 *   <li>{@link #genKeypair()} and the other key operations run in the JVM ({@link WgKeys}); {@code wg} is not needed for them.
 *   <li>{@link #setPeer}/{@link #removePeer}/{@link #showPeers} need a live kernel interface
 *       — Linux production target only. Calling these on macOS without a userspace tunnel
 *       up will throw; that is expected and why dev defaults to {@code mock} mode.
 * </ul>
 *
 * <p>Process invocations are bounded to a 5-second wall clock per call. That's a generous
 * cap for what should be sub-100ms operations; if {@code wg} hangs longer something is
 * structurally wrong and we'd rather surface it than block the request thread.
 */
public class RealWgAdapter implements WgAdapter {

    private static final Logger LOG = Logger.getLogger(RealWgAdapter.class);
    private static final int CALL_TIMEOUT_SECONDS = 5;

    /** Where setup-hub.sh installs the helper since 1.8.0. */
    static final String DEFAULT_HELPER = "/usr/local/libexec/islandr-wg";

    private final boolean useSudo;
    private final String sudo;
    private final WgKeys keys = new WgKeys();

    /**
     * The root-owned helper that peer changes go through, or null where it is
     * not installed. The sudoers file then grants the helper instead of
     * {@code wg set <iface> *}, whose wildcard also allowed
     * {@code preshared-key <any root-only file>} (ADR-0011, R-203).
     *
     * <p>Decided once, at startup: a hub set up before 1.8.0 has neither the
     * helper nor its sudoers line, and an update adds neither. It keeps calling
     * {@code wg} directly until the admin makes the switch and restarts.
     */
    private final String helper;

    /** Directory the short-lived preshared-key file is created in; empty means
     *  the JVM's temp directory. See {@link #createPskFile(String)}. */
    private final String pskDir;

    /** The fallback is harmless below Ubuntu 26.04 and happens for every
     *  preshared-key peer on every boot repush — once per process is news,
     *  every time is noise. */
    private final java.util.concurrent.atomic.AtomicBoolean pskFallbackLogged =
            new java.util.concurrent.atomic.AtomicBoolean();

    public RealWgAdapter(boolean useSudo) {
        this(useSudo, "");
    }

    public RealWgAdapter(boolean useSudo, String pskDir) {
        this(useSudo, pskDir, "");
    }

    public RealWgAdapter(boolean useSudo, String pskDir, String helper) {
        this(useSudo, pskDir, helper, "sudo");
    }

    /** {@code sudo} is a parameter for the tests only. */
    RealWgAdapter(boolean useSudo, String pskDir, String helper, String sudo) {
        this.useSudo = useSudo;
        this.pskDir = pskDir == null ? "" : pskDir;
        this.sudo = sudo;
        // Without sudo there is no grant to narrow, wg runs as this process.
        this.helper = useSudo && helper != null && !helper.isBlank()
                && java.nio.file.Files.isExecutable(java.nio.file.Path.of(helper)) ? helper : null;
    }

    /** Whether peer changes go through the helper rather than {@code wg} itself. */
    public boolean usesHelper() {
        return helper != null;
    }

    /** The program that changes peers: it takes the arguments of {@code wg set}. */
    private String peerCommand() {
        return helper != null ? helper : "wg";
    }

    // Keys are made in-process, see WgKeys: `wg` is only needed for set/show.
    @Override
    public Keypair genKeypair() {
        return keys.genKeypair();
    }

    @Override
    public String derivePublicKey(String privateKey) {
        return keys.derivePublicKey(privateKey);
    }

    @Override
    public String genPsk() {
        return keys.genPsk();
    }

    @Override
    public void setPeer(String iface, String publicKey, String allowedIps, String presharedKey) {
        if (presharedKey == null) {
            runCapture(new String[]{
                    peerCommand(), "set", iface,
                    "peer", publicKey,
                    "allowed-ips", allowedIps
            }, null, useSudo);
            return;
        }
        if (helper != null) {
            // The helper takes the key on standard input: no file, so nothing
            // on disk and no path that could point somewhere else. Empty means
            // "remove the key" and has to be said, not implied by empty input.
            boolean clear = presharedKey.isEmpty();
            runCapture(new String[]{
                    helper, "set", iface,
                    "peer", publicKey,
                    "preshared-key", clear ? "/dev/null" : "/dev/stdin",
                    "allowed-ips", allowedIps
            }, clear ? null : presharedKey + "\n", useSudo);
            return;
        }
        // wg set ... preshared-key takes a file path — write one, use it, delete it.
        java.nio.file.Path tmp = null;
        try {
            tmp = createPskFile(presharedKey);
            try {
                runCapture(new String[]{
                        "wg", "set", iface,
                        "peer", publicKey,
                        "preshared-key", tmp.toString(),
                        "allowed-ips", allowedIps
                }, null, useSudo);
            } catch (WgException e) {
                // wg's whole diagnosis is "fopen: Permission denied". Say what
                // it means here, because this message reaches the admin's
                // screen and the reason does not appear anywhere else.
                if (e.getMessage() != null && e.getMessage().contains("fopen")) {
                    throw new WgException(e.getMessage() + " — wg could not read the preshared-key file "
                            + tmp + ". Where an AppArmor profile for wg exists (Ubuntu 26.04) it may "
                            + "only read under /etc/wireguard; see docs/install.md, \"Preshared keys "
                            + "on Ubuntu 26.04\".", e);
                }
                throw e;
            }
        } catch (java.io.IOException e) {
            throw new WgException("could not write preshared-key temp file: " + e.getMessage(), e);
        } finally {
            if (tmp != null) {
                try { java.nio.file.Files.deleteIfExists(tmp); } catch (java.io.IOException ignored) {}
            }
        }
    }

    /**
     * Creates the file {@code wg set ... preshared-key} will read and returns
     * its path. The caller deletes it.
     *
     * <p>Not simply {@code Files.createTempFile}: Ubuntu 26.04 ships an
     * enforcing AppArmor profile for {@code /usr/bin/wg} whose only file rule
     * is {@code file rw @{etc_rw}/wireguard/{,**}}, and which denies the binary
     * {@code dac_override} and {@code dac_read_search}. A key anywhere else is
     * refused even when {@code wg} runs as root, and {@code wg} says nothing
     * but "fopen: Permission denied". Hence {@code islandr.wg.psk-dir}, which
     * the installer creates under {@code /etc/wireguard}.
     *
     * <p>A missing or unwritable directory falls back to the JVM's temp
     * directory rather than failing the call. Every host installed before this
     * change has no such directory and cannot create one itself (its service
     * user may not write under {@code /etc}), and on anything below 26.04 the
     * old location still works — so the fallback keeps those hosts running
     * instead of breaking them on upgrade.
     */
    java.nio.file.Path createPskFile(String presharedKey) throws IOException {
        java.nio.file.Path file = null;
        if (!pskDir.isEmpty()) {
            try {
                file = java.nio.file.Files.createTempFile(
                        java.nio.file.Path.of(pskDir), "psk-", ".key");
            } catch (IOException | RuntimeException e) {
                if (pskFallbackLogged.compareAndSet(false, true)) {
                    LOG.warnf("preshared-key directory %s unusable (%s) — falling back to the "
                            + "JVM temp directory, which wg cannot read where an AppArmor profile "
                            + "for wg exists (Ubuntu 26.04). See docs/install.md, \"Preshared keys "
                            + "on Ubuntu 26.04\". Logged once.", pskDir, e.getMessage());
                }
            }
        }
        boolean inPskDir = file != null;
        if (file == null) {
            file = java.nio.file.Files.createTempFile("wg-psk-", ".key");
        }
        // In the psk directory: 0640. The AppArmor profile denies wg
        // dac_override, so root reads by the ordinary bits like anyone else,
        // and a 0600 file owned by the service user is closed to it (measured:
        // refused). The installer makes the directory setgid root, the file is
        // born in group root, and group read lets root's wg in. Nobody outside
        // group root gets anything. In the fallback location: 0600, exactly as
        // before — there root still has dac_override.
        var perms = java.util.EnumSet.of(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
        if (inPskDir) perms.add(java.nio.file.attribute.PosixFilePermission.GROUP_READ);
        try {
            java.nio.file.Files.setPosixFilePermissions(file, perms);
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem — nothing to set.
        }
        java.nio.file.Files.writeString(file, presharedKey);
        return file;
    }

    /** A key file lives for one wg call, bounded by {@link #CALL_TIMEOUT_SECONDS};
     *  anything this old is a leftover, never one in use. */
    private static final java.time.Duration STALE_PSK_AGE = java.time.Duration.ofMinutes(1);

    /**
     * Deletes preshared-key files a killed process left behind in
     * {@code islandr.wg.psk-dir}. Called once at startup.
     *
     * <p>Needed because of where the directory is. The old location was the
     * service's private {@code /tmp} ({@code PrivateTmp=true}), gone with the
     * service; this one is on disk under {@code /etc}, which config backups and
     * etckeeper capture. A process killed between writing a key and deleting
     * it would otherwise leave that key there for good. Only files named the
     * way {@link #createPskFile} names them are touched.
     */
    public void sweepStalePskFiles() {
        if (pskDir.isEmpty()) return;
        java.nio.file.Path dir = java.nio.file.Path.of(pskDir);
        if (!java.nio.file.Files.isDirectory(dir)) return;
        java.time.Instant cutoff = Instant.now().minus(STALE_PSK_AGE);
        try (var files = java.nio.file.Files.newDirectoryStream(dir, "psk-*.key")) {
            for (java.nio.file.Path f : files) {
                try {
                    if (java.nio.file.Files.getLastModifiedTime(f).toInstant().isBefore(cutoff)) {
                        java.nio.file.Files.deleteIfExists(f);
                        LOG.warnf("removed a leftover preshared-key file %s", f);
                    }
                } catch (IOException e) {
                    LOG.warnf("could not remove leftover preshared-key file %s: %s", f, e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.debugf("preshared-key sweep of %s skipped: %s", pskDir, e.getMessage());
        }
    }

    @Override
    public void removePeer(String iface, String publicKey) {
        runCapture(new String[]{
                peerCommand(), "set", iface,
                "peer", publicKey,
                "remove"
        }, null, useSudo);
    }

    @Override
    public List<PeerStatus> showPeers(String iface) {
        String output = runCapture(new String[]{"wg", "show", iface, "dump"}, null, useSudo);
        return parseShowDump(output);
    }

    @Override
    public void setIfMtu(String iface, int mtu) {
        runCapture(new String[]{"ip", "link", "set", iface, "mtu", String.valueOf(mtu)}, null, useSudo);
    }

    @Override
    public ProbeResult probeServerDetailed(String iface) {
        try {
            String dump = runCapture(new String[]{"wg", "show", iface, "dump"}, null, useSudo);
            String[] lines = dump.split("\n");
            String firstLine = lines[0].trim();
            String[] fields = firstLine.split("\t");
            if (fields.length < 3) {
                return ProbeResult.failed("wg show " + iface + " dump: unexpected output format");
            }
            String publicKey = fields[1];
            int listenPort;
            try { listenPort = Integer.parseInt(fields[2]); } catch (NumberFormatException e) { listenPort = 51820; }
            int peerCount = (int) java.util.Arrays.stream(lines).skip(1).filter(l -> !l.isBlank()).count();

            // ip link show <iface> — no sudo needed, graceful fallback
            String ifStatus = "unknown";
            int mtu = 0;
            try {
                String ipLink = runCapture(new String[]{"ip", "link", "show", iface}, null, false);
                if (ipLink.contains("<") && ipLink.contains(">")) {
                    String flags = ipLink.substring(ipLink.indexOf('<') + 1, ipLink.indexOf('>'));
                    ifStatus = flags.contains("UP") ? "up" : "down";
                }
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("mtu (\\d+)").matcher(ipLink);
                if (m.find()) mtu = Integer.parseInt(m.group(1));
            } catch (Exception e) {
                LOG.debugf("ip link show %s not available: %s", iface, e.getMessage());
            }

            // ip -o addr show <iface> — same posture as ip link: no sudo, optional.
            String ipv4Cidr = null;
            String ipv6Cidr = null;
            try {
                String ipAddr = runCapture(new String[]{"ip", "-o", "addr", "show", iface}, null, false);
                ipv4Cidr = parseIfAddr(ipAddr, false);
                ipv6Cidr = parseIfAddr(ipAddr, true);
            } catch (Exception e) {
                LOG.debugf("ip addr show %s not available: %s", iface, e.getMessage());
            }

            return ProbeResult.ok(new ServerInfo(publicKey, listenPort, peerCount, ifStatus, mtu, ipv4Cidr, ipv6Cidr));
        } catch (WgException e) {
            LOG.infof("wg probe failed for iface %s: %s", iface, e.getMessage());
            return ProbeResult.failed(e.getMessage());
        }
    }

    /**
     * Parse {@code ip -o addr show <iface>} and return the interface's network in
     * CIDR form — {@code 10.77.140.1/24} on the interface becomes
     * {@code 10.77.140.0/24}. The settings field this pre-fills validates peer IPs
     * against a subnet, so the host address on its own would be wrong there.
     *
     * <p>Link-local addresses (IPv6 {@code scope link}) are skipped; the first
     * remaining address of the requested family wins. Returns {@code null} when the
     * family is absent or the output is not parseable — the probe degrades to
     * "could not determine", never to a guess.
     */
    static String parseIfAddr(String ipAddrOutput, boolean ipv6) {
        if (ipAddrOutput == null || ipAddrOutput.isBlank()) return null;
        String token = ipv6 ? "inet6" : "inet";
        for (String line : ipAddrOutput.split("\n")) {
            if (ipv6 && line.contains("scope link")) continue;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\\b" + token + " (\\S+)/(\\d+)\\b").matcher(line);
            if (!m.find()) continue;
            // "inet" is a prefix of "inet6" — reject an IPv6 line matched as IPv4.
            if (!ipv6 && m.group(1).contains(":")) continue;
            String network = toNetworkAddress(m.group(1), Integer.parseInt(m.group(2)));
            if (network != null) return network + "/" + m.group(2);
        }
        return null;
    }

    /** Mask an address down to its network address. Null when unparseable. */
    private static String toNetworkAddress(String address, int prefixLen) {
        byte[] bytes;
        try {
            java.net.InetAddress addr = java.net.InetAddress.getByName(address);
            bytes = addr.getAddress();
        } catch (Exception e) {
            return null;
        }
        if (prefixLen < 0 || prefixLen > bytes.length * 8) return null;
        for (int bit = prefixLen; bit < bytes.length * 8; bit++) {
            bytes[bit / 8] &= (byte) ~(1 << (7 - (bit % 8)));
        }
        return bytes.length == 4 ? formatIpv4(bytes) : formatIpv6(bytes);
    }

    private static String formatIpv4(byte[] b) {
        return (b[0] & 0xff) + "." + (b[1] & 0xff) + "." + (b[2] & 0xff) + "." + (b[3] & 0xff);
    }

    /**
     * RFC 5952 textual form: lowercase hex, no leading zeros, the longest run of
     * two or more zero groups collapsed to "::". InetAddress.getHostAddress()
     * returns the uncompressed form, which would not match what an operator
     * typed into the settings field.
     */
    private static String formatIpv6(byte[] b) {
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) groups[i] = ((b[i * 2] & 0xff) << 8) | (b[i * 2 + 1] & 0xff);

        int bestStart = -1, bestLen = 0, start = -1, len = 0;
        for (int i = 0; i < 8; i++) {
            if (groups[i] == 0) {
                if (start < 0) start = i;
                len++;
                if (len > bestLen) { bestLen = len; bestStart = start; }
            } else {
                start = -1;
                len = 0;
            }
        }
        if (bestLen < 2) { bestStart = -1; }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (bestStart >= 0 && i == bestStart) {
                sb.append("::");
                i += bestLen - 1;
                continue;
            }
            if (sb.length() > 0 && !sb.toString().endsWith("::")) sb.append(':');
            sb.append(Integer.toHexString(groups[i]));
        }
        return sb.toString();
    }

    /**
     * Parse the tab-separated output of {@code wg show <iface> dump}.
     *
     * <p>First line is the interface itself (private key, public key, listen port, fwmark).
     * Each subsequent line is one peer:
     * <pre>
     *   public-key  preshared-key  endpoint  allowed-ips  latest-handshake  rx  tx  persistent-keepalive
     * </pre>
     * "(none)" appears in place of missing values. Visible for tests.
     */
    static List<PeerStatus> parseShowDump(String dumpOutput) {
        List<PeerStatus> peers = new ArrayList<>();
        String[] lines = dumpOutput.split("\n");
        // skip line 0 (interface header)
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            String[] fields = line.split("\t");
            if (fields.length < 7) continue;

            String pubKey = fields[0];
            String psk = "(none)".equals(fields[1]) ? null : fields[1];
            String endpoint = "(none)".equals(fields[2]) ? null : fields[2];
            String allowedIps = fields[3];
            long handshakeEpoch = parseLong(fields[4]);
            Instant lastHandshake = handshakeEpoch > 0 ? Instant.ofEpochSecond(handshakeEpoch) : null;
            long rx = parseLong(fields[5]);
            long tx = parseLong(fields[6]);

            peers.add(new PeerStatus(pubKey, psk, endpoint, allowedIps, lastHandshake, rx, tx));
        }
        return peers;
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Run a command, optionally piping {@code stdin}, and return stdout as a string.
     * Throws {@link WgException} on non-zero exit or timeout.
     *
     * <p>If {@code sudo} is true, the argv is prefixed with {@code "sudo"}. The caller
     * decides per-invocation because not every {@code wg} subcommand needs privilege
     * ({@code genkey}/{@code pubkey} are pure userspace).
     */
    private String runCapture(String[] command, String stdin, boolean sudo) {
        String[] effective;
        if (sudo) {
            effective = new String[command.length + 1];
            effective[0] = this.sudo;
            System.arraycopy(command, 0, effective, 1, command.length);
        } else {
            effective = command;
        }
        ProcessBuilder pb = new ProcessBuilder(effective).redirectErrorStream(false);
        Process proc;
        try {
            proc = pb.start();
        } catch (IOException e) {
            throw new WgException("failed to start " + command[0] + ": " + e.getMessage(), e);
        }

        if (stdin != null) {
            try (var out = proc.getOutputStream()) {
                out.write(stdin.getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new WgException("failed to write stdin to " + command[0], e);
            }
        }

        String stdout = readStream(proc.getInputStream());
        String stderr = readStream(proc.getErrorStream());

        boolean finished;
        try {
            finished = proc.waitFor(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            proc.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new WgException(command[0] + " interrupted", e);
        }
        if (!finished) {
            proc.destroyForcibly();
            throw new WgException(command[0] + " timed out after " + CALL_TIMEOUT_SECONDS + "s");
        }
        if (proc.exitValue() != 0) {
            LOG.warnf("%s exited with %d. stderr: %s", command[0], proc.exitValue(), stderr);
            throw new WgException(command[0] + " exited " + proc.exitValue() + ": "
                    + (sudo ? explain(command[0], stderr.trim()) : stderr.trim()));
        }
        return stdout;
    }

    /**
     * sudo's own refusal names neither the command nor the fix — sudo-rs says
     * "I'm sorry islandr. I'm afraid I can't do that" — and this text reaches
     * the admin's screen. Only the last line counts: under ProtectSystem=strict
     * classic sudo prints a harmless warning of its own ahead of a real error.
     */
    private static String explain(String command, String stderr) {
        String last = stderr.substring(stderr.lastIndexOf('\n') + 1);
        if (!last.startsWith("sudo:") && !last.startsWith("sudo-rs:")) return stderr;
        return stderr + " — sudo refused to run " + command + " for the islandr user. Check its line "
                + "in /etc/sudoers.d/islandr; see docs/install.md, \"Narrowing the wg grant\".";
    }

    private static String readStream(java.io.InputStream is) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append("\n");
            }
        } catch (IOException e) {
            throw new WgException("failed to read process stream", e);
        }
        return sb.toString();
    }
}
