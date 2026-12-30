package de.chriscohnen.islandr.wg;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code docs/install/islandr-wg}, the root-owned helper the sudoers file names
 * instead of {@code wg set <iface> *} (ADR-0011, amendment for 1.8.0; R-203).
 *
 * <p>The script runs as root on behalf of a process that may be compromised, so
 * what it refuses matters more than what it lets through. The tests run the
 * shipped file with one line changed: the fixed {@code PATH} points at a
 * recording stand-in for {@code wg}.
 */
@DisabledOnOs(OS.WINDOWS)
class WgHelperScriptTest {

    private static final Path SCRIPT = Path.of("docs/install/islandr-wg");
    private static final Path INSTALLER = Path.of("docs/install/setup-hub.sh");

    private static final String KEY = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=";
    private static final String PSK = "/UwcSPg38hW/D9Y3tcS1FOV0K1wuURMbS0sesJEP5ak=";
    private static final String IPS = "10.8.0.5/32,fd00:8::5/128,192.168.10.0/24";

    @TempDir Path dir;
    private Path script;

    @BeforeEach
    void prepare() throws Exception {
        Path bin = Files.createDirectory(dir.resolve("bin"));
        Path wg = bin.resolve("wg");
        Files.writeString(wg, """
                #!/bin/bash
                printf '%%s\\n' "$@" > '%1$s/args'
                [[ " $* " == *" /dev/stdin "* ]] && /bin/cat /dev/stdin > '%1$s/stdin'
                exit "$(/bin/cat '%1$s/exit' 2>/dev/null || echo 0)"
                """.formatted(dir));
        assertThat(wg.toFile().setExecutable(true)).isTrue();

        String shipped = Files.readString(SCRIPT);
        String patched = shipped.replaceFirst("(?m)^PATH=.*$", "PATH='" + bin + "'");
        assertThat(patched).as("the script fixes its own PATH").isNotEqualTo(shipped);
        script = dir.resolve("islandr-wg");
        Files.writeString(script, patched);
    }

    @Test
    void setsAPeerWithoutAPresharedKey() throws Exception {
        Result r = run(null, "set", "wg0", "peer", KEY, "allowed-ips", IPS);

        assertThat(r.exit()).as(r.err()).isZero();
        assertThat(wgArgs()).containsExactly("set", "wg0", "peer", KEY, "allowed-ips", IPS);
    }

    @Test
    void passesThePresharedKeyOnStandardInputAndNeverAsAnArgument() throws Exception {
        Result r = run(PSK, "set", "wg0", "peer", KEY,
                "preshared-key", "/dev/stdin", "allowed-ips", IPS);

        assertThat(r.exit()).as(r.err()).isZero();
        assertThat(wgArgs()).containsExactly("set", "wg0", "peer", KEY,
                "preshared-key", "/dev/stdin", "allowed-ips", IPS);
        assertThat(Files.readString(dir.resolve("stdin")).strip()).isEqualTo(PSK);
    }

    @Test
    void clearsThePresharedKeyOnlyWhenAskedInSoManyWords() throws Exception {
        Result r = run(null, "set", "wg0", "peer", KEY,
                "preshared-key", "/dev/null", "allowed-ips", IPS);

        assertThat(r.exit()).as(r.err()).isZero();
        assertThat(wgArgs()).containsExactly("set", "wg0", "peer", KEY,
                "preshared-key", "/dev/null", "allowed-ips", IPS);
    }

    @Test
    void removesAPeer() throws Exception {
        Result r = run(null, "set", "wg0", "peer", KEY, "remove");

        assertThat(r.exit()).as(r.err()).isZero();
        assertThat(wgArgs()).containsExactly("set", "wg0", "peer", KEY, "remove");
    }

    @Test
    void handsBackTheExitCodeOfWg() throws Exception {
        Files.writeString(dir.resolve("exit"), "7");

        assertThat(run(null, "set", "wg0", "peer", KEY, "remove").exit()).isEqualTo(7);
        assertThat(run(PSK, "set", "wg0", "peer", KEY,
                "preshared-key", "/dev/stdin", "allowed-ips", IPS).exit()).isEqualTo(7);
    }

    static Stream<List<String>> refusedArguments() {
        return Stream.of(
                // R-203: the reason the helper exists.
                List.of("set", "wg0", "peer", KEY, "preshared-key", "/etc/wireguard/wg0.key", "allowed-ips", IPS),
                List.of("set", "wg0", "peer", KEY, "preshared-key", "/etc/wireguard/islandr/psk-1.key", "allowed-ips", IPS),
                List.of("set", "wg0", "peer", KEY, "preshared-key", "/dev/stdin/../../etc/shadow", "allowed-ips", IPS),
                List.of("set", "wg0", "peer", KEY, "preshared-key", "/dev/fd/3", "allowed-ips", IPS),
                // Interface settings and everything else wg set can do.
                List.of("set", "wg0", "private-key", "/etc/shadow"),
                List.of("set", "wg0", "listen-port", "1"),
                List.of("set", "wg0", "peer", KEY, "endpoint", "192.0.2.1:51820"),
                List.of("set", "wg0", "peer", KEY, "persistent-keepalive", "1"),
                // A second instruction smuggled in behind a valid one.
                List.of("set", "wg0", "peer", KEY, "remove", "peer", KEY, "preshared-key", "/etc/shadow"),
                List.of("set", "wg0", "peer", KEY, "allowed-ips", IPS, "preshared-key", "/etc/shadow"),
                List.of("set", "wg0", "peer", KEY, "allowed-ips", IPS, "private-key", "/etc/shadow"),
                List.of("set", "wg0", "peer", KEY, "allowed-ips", IPS + " preshared-key /etc/shadow"),
                List.of("set", "wg0", "peer", KEY, "allowed-ips", IPS + "\npreshared-key"),
                // Malformed values.
                List.of("set", "wg0", "peer", KEY.substring(1), "remove"),
                List.of("set", "wg0", "peer", KEY + "\n", "remove"),
                List.of("set", "wg0", "peer", "../../../../../../../../../../../etc/shadow=", "remove"),
                List.of("set", "wg0", "peer", KEY, "allowed-ips", ""),
                List.of("set", "wg0", "peer", KEY, "allowed-ips", "10.8.0.5"),
                List.of("set", "wg0", "peer", KEY, "allowed-ips", "10.8.0.5/32,"),
                List.of("set", "wg0", "peer", KEY, "allowed-ips", "$(id)/32"),
                List.of("set", "--help", "peer", KEY, "remove"),
                List.of("set", "wg0/../wg1", "peer", KEY, "remove"),
                // Other wg commands: the interface's private key is in showconf.
                List.of("showconf", "wg0"),
                List.of("show", "wg0", "private-key"),
                List.of("syncconf", "wg0", "/etc/shadow"),
                List.of("set", "wg0"),
                List.of());
    }

    @ParameterizedTest
    @MethodSource("refusedArguments")
    void refusesEverythingElseWithoutCallingWg(List<String> args) throws Exception {
        Result r = run(PSK, args.toArray(String[]::new));

        assertThat(r.exit()).isEqualTo(2);
        assertThat(r.err()).startsWith("islandr-wg: refused: ");
        assertThat(dir.resolve("args")).as("wg must not run").doesNotExist();
    }

    static Stream<String> refusedKeys() {
        return Stream.of("", "\n", "root:$6$abc:19000:0:99999:7:::", PSK.substring(1), PSK + "A",
                "x".repeat(100_000));
    }

    /**
     * An empty standard input is refused rather than read as "clear the key":
     * a caller that lost its pipe must not silently weaken a peer. What was
     * read is never echoed, or the refusal itself would print the file.
     */
    @ParameterizedTest
    @MethodSource("refusedKeys")
    void refusesAnythingOnStandardInputThatIsNotAKey(String input) throws Exception {
        Result r = run(input, "set", "wg0", "peer", KEY,
                "preshared-key", "/dev/stdin", "allowed-ips", IPS);

        assertThat(r.exit()).isEqualTo(2);
        assertThat(r.err()).isEqualTo("islandr-wg: refused: standard input is not a preshared key\n");
        assertThat(dir.resolve("args")).as("wg must not run").doesNotExist();
    }

    /** setup-hub.sh is downloaded on its own, so it carries the helper inline. */
    @Test
    void theInstallerCarriesExactlyThisHelper() throws Exception {
        String installer = Files.readString(INSTALLER);
        String open = "<<'ISLANDR_WG'\n";
        int from = installer.indexOf(open);
        assertThat(from).as("heredoc ISLANDR_WG in setup-hub.sh").isPositive();
        int to = installer.indexOf("\nISLANDR_WG\n", from);

        assertThat(installer.substring(from + open.length(), to + 1)).isEqualTo(Files.readString(SCRIPT));
    }

    private record Result(int exit, String err) {}

    private Result run(String stdin, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("/bin/bash", "-p", script.toString()));
        cmd.addAll(List.of(args));
        Path err = dir.resolve("err");
        Process p = new ProcessBuilder(cmd)
                .redirectError(err.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        try (var out = p.getOutputStream()) {
            if (stdin != null) out.write(stdin.getBytes(StandardCharsets.UTF_8));
        } catch (java.io.IOException closedEarly) {
            // The script stopped reading; its exit code is what counts.
        }
        assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
        return new Result(p.exitValue(), Files.readString(err));
    }

    private List<String> wgArgs() throws Exception {
        return Files.readAllLines(dir.resolve("args"));
    }
}
