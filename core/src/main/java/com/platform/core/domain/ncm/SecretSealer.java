package com.platform.core.domain.ncm;

import com.platform.core.domain.DomainException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/**
 * AES-256-GCM sealing for NCM secrets and configurations. The key comes from a file outside the database.
 * With no key configured every operation fails closed; nothing is ever stored unsealed.
 */
@Component
public class SecretSealer {

    private static final Logger LOG = LoggerFactory.getLogger(SecretSealer.class);
    public static final String ERR_KEY_UNAVAILABLE = "NCM_SECRET_KEY_UNAVAILABLE";
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecureRandom random = new SecureRandom();
    private final byte[] key;
    private final String keyId;

    public SecretSealer(@Value("${platform.secrets.key-file:}") String keyFile) {
        this.key = load(keyFile);
        this.keyId = key == null ? null : HexFormat.of().formatHex(sha256(key)).substring(0, 16);
    }

    public record Sealed(byte[] nonce, byte[] ciphertext, String keyId) {
    }

    public Sealed seal(byte[] plaintext, String associatedData) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            return new Sealed(nonce, cipher(Cipher.ENCRYPT_MODE, nonce, associatedData).doFinal(plaintext), keyId);
        } catch (GeneralSecurityException e) {
            throw new DomainException("INTERNAL_ERROR", "Sealing failed");
        }
    }

    public byte[] open(Sealed sealed, String associatedData) {
        requireKey();
        if (!keyId.equals(sealed.keyId())) {
            throw new DomainException(ERR_KEY_UNAVAILABLE, "Stored value was sealed with a different key");
        }
        try {
            return cipher(Cipher.DECRYPT_MODE, sealed.nonce(), associatedData).doFinal(sealed.ciphertext());
        } catch (GeneralSecurityException e) {
            throw new DomainException("DATA_INTEGRITY_ERROR", "Sealed value failed authentication");
        }
    }

    /** Short keyed digest used to show that a redacted value changed without revealing it. */
    public String redactionTag(String value) {
        requireKey();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update("ncm-redaction\u0000".getBytes(StandardCharsets.UTF_8));
            byte[] digest = mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 4);
        } catch (GeneralSecurityException e) {
            throw new DomainException("INTERNAL_ERROR", "Redaction failed");
        }
    }

    /** Keyed digest used to detect a changed configuration. Unkeyed, it would let secrets be guessed offline. */
    public String contentDigest(byte[] content) {
        requireKey();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update("ncm-content\u0000".getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(content));
        } catch (GeneralSecurityException e) {
            throw new DomainException("INTERNAL_ERROR", "Digest failed");
        }
    }

    private Cipher cipher(int mode, byte[] nonce, String associatedData) throws GeneralSecurityException {
        requireKey();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(associatedData.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private void requireKey() {
        if (key == null) {
            throw new DomainException(ERR_KEY_UNAVAILABLE, "No secret key is configured");
        }
    }

    /** Null when unconfigured. A configured but unusable file stops startup rather than being ignored. */
    private static byte[] load(String keyFile) {
        if (keyFile == null || keyFile.isBlank()) {
            return null;
        }
        try {
            byte[] raw = Files.readAllBytes(Path.of(keyFile.trim()));
            byte[] decoded = raw.length == KEY_BYTES ? raw
                    : Base64.getDecoder().decode(new String(raw, StandardCharsets.US_ASCII).trim());
            if (decoded.length != KEY_BYTES) {
                throw new IllegalStateException("platform.secrets.key-file must hold exactly 32 bytes");
            }
            warnIfWorldReadable(Path.of(keyFile.trim()));
            return Arrays.copyOf(decoded, KEY_BYTES);
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("platform.secrets.key-file cannot be read as a 32-byte key");
        }
    }

    private static void warnIfWorldReadable(Path file) throws IOException {
        try {
            if (Files.getPosixFilePermissions(file).contains(PosixFilePermission.OTHERS_READ)) {
                LOG.warn("platform.secrets.key-file is readable by every local user; restrict its permissions");
            }
        } catch (UnsupportedOperationException ignored) {
            // Not a POSIX file system.
        }
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
