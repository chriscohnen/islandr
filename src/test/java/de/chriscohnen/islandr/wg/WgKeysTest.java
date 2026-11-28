package de.chriscohnen.islandr.wg;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The keys both adapters hand out are made here, in the JVM, without a {@code wg} binary. */
class WgKeysTest {

    private final WgKeys keys = new WgKeys();

    @Test
    void aPrivateKey_isClampedLikeWgGenkeyDoes() {
        for (int i = 0; i < 50; i++) {
            byte[] scalar = Base64.getDecoder().decode(keys.genKeypair().privateKey());
            assertThat(scalar).hasSize(32);
            assertThat(scalar[0] & 7).as("low three bits cleared").isZero();
            assertThat(scalar[31] & 0x80).as("top bit cleared").isZero();
            assertThat(scalar[31] & 0x40).as("second-highest bit set").isEqualTo(0x40);
        }
    }

    @Test
    void thePublicKey_derivesFromThePrivateOne_andKeysDiffer() {
        WgAdapter.Keypair a = keys.genKeypair();
        WgAdapter.Keypair b = keys.genKeypair();
        assertThat(keys.derivePublicKey(a.privateKey())).isEqualTo(a.publicKey());
        assertThat(a.publicKey()).hasSize(44).endsWith("=");
        assertThat(a.privateKey()).isNotEqualTo(b.privateKey());
    }

    @Test
    void aPresharedKey_is32RandomBytes() {
        String psk = keys.genPsk();
        assertThat(Base64.getDecoder().decode(psk)).hasSize(32);
        assertThat(keys.genPsk()).isNotEqualTo(psk);
    }

    @Test
    void anEmptyPrivateKey_isRefused() {
        assertThatThrownBy(() -> keys.derivePublicKey(" ")).isInstanceOf(WgException.class);
    }
}
