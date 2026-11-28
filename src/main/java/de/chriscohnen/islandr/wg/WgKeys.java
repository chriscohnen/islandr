package de.chriscohnen.islandr.wg;

import javax.crypto.KeyAgreement;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPrivateKeySpec;
import java.security.spec.XECPublicKeySpec;
import java.util.Base64;

/**
 * WireGuard keys made inside the process, through the JDK's X25519 provider: no {@code wg}
 * binary, no pipe a private key could be read from, and the same code on every adapter.
 *
 * <p>Raw Curve25519 (little-endian, 32 bytes, base64) is the WireGuard encoding. A private key
 * is clamped the way {@code wg genkey} does, so it looks the same to anything that reads it.
 *
 * <p>An instance, not statics: the {@link SecureRandom} must be seeded when the process runs,
 * not when the native image is built.
 */
final class WgKeys {

    private static final BigInteger CURVE25519_BASEPOINT_U = BigInteger.valueOf(9);

    private final SecureRandom random = new SecureRandom();

    WgAdapter.Keypair genKeypair() {
        byte[] scalar = new byte[32];
        random.nextBytes(scalar);
        scalar[0] &= (byte) 248;
        scalar[31] &= (byte) 127;
        scalar[31] |= 64;
        String privateKey = Base64.getEncoder().encodeToString(scalar);
        return new WgAdapter.Keypair(privateKey, derivePublicKey(privateKey));
    }

    String genPsk() {
        byte[] psk = new byte[32];
        random.nextBytes(psk);
        return Base64.getEncoder().encodeToString(psk);
    }

    String derivePublicKey(String privateKey) {
        if (privateKey == null || privateKey.isBlank()) {
            throw new WgException("derivePublicKey: empty private key");
        }
        byte[] scalar = Base64.getDecoder().decode(privateKey.trim());
        try {
            KeyFactory kf = KeyFactory.getInstance("XDH");
            PrivateKey priv = kf.generatePrivate(new XECPrivateKeySpec(NamedParameterSpec.X25519, scalar));
            PublicKey basepoint = kf.generatePublic(new XECPublicKeySpec(NamedParameterSpec.X25519, CURVE25519_BASEPOINT_U));

            KeyAgreement ka = KeyAgreement.getInstance("XDH");
            ka.init(priv);
            ka.doPhase(basepoint, true);
            // X25519(scalar, basepoint) is exactly the WireGuard public key, RFC 7748
            // little-endian encoding — the same bytes generateSecret returns.
            return Base64.getEncoder().encodeToString(ka.generateSecret());
        } catch (GeneralSecurityException e) {
            throw new WgException("X25519 public-key derivation failed", e);
        }
    }
}
