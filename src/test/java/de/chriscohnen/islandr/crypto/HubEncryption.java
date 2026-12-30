package de.chriscohnen.islandr.crypto;

import javax.crypto.spec.SecretKeySpec;
import java.util.Arrays;

/** The encryption of some other hub, to stand in for {@link EncryptionService} with {@code QuarkusMock}. */
public final class HubEncryption {

    private HubEncryption() {}

    /** A hub whose key consists of this one byte; two hubs with different bytes cannot read each other's values. */
    public static EncryptionService withKey(int b) {
        byte[] raw = new byte[32];
        Arrays.fill(raw, (byte) b);
        return with(new SecretKeySpec(raw, "AES"));
    }

    /** A hub without {@code ISLANDR_ENCRYPTION_KEY}. */
    public static EncryptionService withoutKey() {
        return with(null);
    }

    /** A hub whose key is valid base64 but not an AES key: every attempt to use it fails. */
    public static EncryptionService withUnusableKey() {
        return with(new SecretKeySpec(new byte[20], "AES"));
    }

    private static EncryptionService with(SecretKeySpec key) {
        EncryptionService s = new EncryptionService();
        try {
            var f = EncryptionService.class.getDeclaredField("key");
            f.setAccessible(true);
            f.set(s, key);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return s;
    }
}
