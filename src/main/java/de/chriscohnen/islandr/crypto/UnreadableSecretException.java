package de.chriscohnen.islandr.crypto;

/**
 * A stored value was encrypted with another {@code ISLANDR_ENCRYPTION_KEY} than the one this hub has,
 * or is damaged. Nothing is wrong with the request; the hub lacks what it needs to read its own data.
 */
public class UnreadableSecretException extends IllegalStateException {

    public UnreadableSecretException(Throwable cause) {
        super("this hub cannot read the stored secret: it was encrypted with another ISLANDR_ENCRYPTION_KEY. "
                + "Start Islandr with that key, or store the secret again (for a device: issue a new key)", cause);
    }
}
