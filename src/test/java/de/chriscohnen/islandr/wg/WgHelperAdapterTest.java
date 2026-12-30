package de.chriscohnen.islandr.wg;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Which command {@link RealWgAdapter} hands to sudo (R-203). With the helper
 * installed it is the only way in; without it — every hub set up before 1.8.0,
 * whose sudoers an update does not touch — the plain {@code wg set} has to keep
 * working exactly as before.
 */
@DisabledOnOs(OS.WINDOWS)
class WgHelperAdapterTest {

    private static final String KEY = "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=";
    private static final String PSK = "/UwcSPg38hW/D9Y3tcS1FOV0K1wuURMbS0sesJEP5ak=";

    @TempDir Path dir;
    private Path sudo;
    private Path helper;
    private Path pskDir;

    @BeforeEach
    void prepare() throws Exception {
        pskDir = Files.createDirectory(dir.resolve("psk"));
        helper = executable("islandr-wg", "#!/bin/sh\n");
        // Records what it was asked to run, and the key if one arrives on stdin.
        sudo = executable("sudo", """
                #!/bin/bash
                printf '%%s\\n' "$@" > '%1$s/args'
                [[ " $* " == *" /dev/stdin "* ]] && /bin/cat > '%1$s/stdin'
                exit 0
                """.formatted(dir));
    }

    @Test
    void usesTheHelperWhereItIsInstalled() throws Exception {
        adapter(helper).setPeer("wg0", KEY, "10.8.0.5/32", null);

        assertThat(sudoArgs()).containsExactly(helper.toString(), "set", "wg0",
                "peer", KEY, "allowed-ips", "10.8.0.5/32");
    }

    @Test
    void handsThePresharedKeyToTheHelperOnStandardInputAndWritesNoFile() throws Exception {
        adapter(helper).setPeer("wg0", KEY, "10.8.0.5/32", PSK);

        assertThat(sudoArgs()).containsExactly(helper.toString(), "set", "wg0",
                "peer", KEY, "preshared-key", "/dev/stdin", "allowed-ips", "10.8.0.5/32");
        assertThat(Files.readString(dir.resolve("stdin")).strip()).isEqualTo(PSK);
        try (var files = Files.list(pskDir)) {
            assertThat(files).as("no key material on disk").isEmpty();
        }
    }

    /** An empty key is how PeerService says "remove the preshared key". */
    @Test
    void clearsThePresharedKeyThroughTheHelper() throws Exception {
        adapter(helper).setPeer("wg0", KEY, "10.8.0.5/32", "");

        assertThat(sudoArgs()).containsExactly(helper.toString(), "set", "wg0",
                "peer", KEY, "preshared-key", "/dev/null", "allowed-ips", "10.8.0.5/32");
    }

    @Test
    void removesAPeerThroughTheHelper() throws Exception {
        adapter(helper).removePeer("wg0", KEY);

        assertThat(sudoArgs()).containsExactly(helper.toString(), "set", "wg0", "peer", KEY, "remove");
    }

    /** Its sudoers line names wg and has no pattern, so it needs no helper. */
    @Test
    void stillReadsTheInterfaceWithWgItself() throws Exception {
        adapter(helper).showPeers("wg0");

        assertThat(sudoArgs()).containsExactly("wg", "show", "wg0", "dump");
    }

    @Test
    void aHubWithoutTheHelperKeepsCallingWg() throws Exception {
        RealWgAdapter adapter = adapter(dir.resolve("missing"));

        adapter.removePeer("wg0", KEY);
        assertThat(sudoArgs()).containsExactly("wg", "set", "wg0", "peer", KEY, "remove");

        adapter.setPeer("wg0", KEY, "10.8.0.5/32", PSK);
        List<String> args = sudoArgs();
        assertThat(args).startsWith("wg", "set", "wg0", "peer", KEY, "preshared-key");
        assertThat(Path.of(args.get(6)).getParent()).isEqualTo(pskDir);
    }

    /** Without sudo there is no grant to narrow: wg runs with its own capabilities. */
    @Test
    void doesNotUseTheHelperWithoutSudo() {
        assertThat(new RealWgAdapter(false, pskDir.toString(), helper.toString(), sudo.toString()).usesHelper())
                .isFalse();
    }

    @Test
    void saysWhatToCheckWhenSudoRefusesTheHelper() throws Exception {
        sudo = executable("sudo", "#!/bin/sh\necho 'sudo: a password is required' >&2\nexit 1\n");

        assertThatThrownBy(() -> adapter(helper).removePeer("wg0", KEY))
                .isInstanceOf(WgException.class)
                .hasMessageContaining("a password is required")
                .hasMessageContaining("/etc/sudoers.d/islandr")
                .hasMessageContaining(helper.toString());
    }

    /**
     * Under ProtectSystem=strict classic sudo prints a harmless warning of its
     * own ahead of the real error. That must not be read as a refusal.
     */
    @Test
    void doesNotBlameSudoersForAnErrorOfWgItself() throws Exception {
        sudo = executable("sudo", """
                #!/bin/sh
                echo 'sudo: /run/sudo/ts: Read-only file system' >&2
                echo 'Unable to modify interface: No such device' >&2
                exit 1
                """);

        assertThatThrownBy(() -> adapter(helper).removePeer("wg0", KEY))
                .isInstanceOf(WgException.class)
                .hasMessageContaining("No such device")
                .hasMessageNotContaining("/etc/sudoers.d/islandr");
    }

    private RealWgAdapter adapter(Path helperPath) {
        return new RealWgAdapter(true, pskDir.toString(), helperPath.toString(), sudo.toString());
    }

    private Path executable(String name, String content) throws Exception {
        Path f = dir.resolve(name);
        Files.writeString(f, content);
        assertThat(f.toFile().setExecutable(true)).isTrue();
        return f;
    }

    private List<String> sudoArgs() throws Exception {
        return Files.readAllLines(dir.resolve("args"));
    }
}
