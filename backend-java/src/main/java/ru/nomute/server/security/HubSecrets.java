package ru.nomute.server.security;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/** Hub-compatible Fernet credentials and SHA-256 session identifiers; no credential re-encryption on upgrade. */
public final class HubSecrets {
    private final byte[] signingKey;
    private final byte[] encryptionKey;
    private static final SecureRandom RANDOM = new SecureRandom();

    public HubSecrets(String encodedKey) {
        byte[] key;
        try {
            key = Base64.getUrlDecoder().decode(encodedKey);
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new IllegalArgumentException("HUB_SECRET_KEY must be a Fernet key");
        }
        if (key.length != 32) throw new IllegalArgumentException("HUB_SECRET_KEY must be a Fernet key");
        signingKey = Arrays.copyOfRange(key, 0, 16);
        encryptionKey = Arrays.copyOfRange(key, 16, 32);
        Arrays.fill(key, (byte) 0);
    }

    public String encrypt(String plain) {
        byte[] iv = new byte[16];
        RANDOM.nextBytes(iv);
        try {
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, iv);
            byte[] encrypted = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] signed = ByteBuffer.allocate(25 + encrypted.length).put((byte) 0x80)
                    .putLong(Instant.now().getEpochSecond()).put(iv).put(encrypted).array();
            return Base64.getUrlEncoder().encodeToString(ByteBuffer.allocate(signed.length + 32)
                    .put(signed).put(sign(signed)).array());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot encrypt stored secret", ex);
        }
    }

    public String decrypt(String token) {
        try {
            byte[] raw = Base64.getUrlDecoder().decode(token);
            if (raw.length < 73 || raw[0] != (byte) 0x80 || (raw.length - 57) % 16 != 0) {
                throw new GeneralSecurityException();
            }
            byte[] signed = Arrays.copyOf(raw, raw.length - 32);
            if (!MessageDigest.isEqual(sign(signed), Arrays.copyOfRange(raw, raw.length - 32, raw.length))) {
                throw new GeneralSecurityException();
            }
            // Hub decrypts credentials without a TTL; old valid credentials must survive upgrades.
            return new String(cipher(Cipher.DECRYPT_MODE, Arrays.copyOfRange(raw, 9, 25))
                    .doFinal(Arrays.copyOfRange(raw, 25, raw.length - 32)), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException | NullPointerException ex) {
            throw new IllegalStateException("Cannot decrypt stored secret; check HUB_SECRET_KEY");
        }
    }

    private Cipher cipher(int mode, byte[] iv) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(mode, new SecretKeySpec(encryptionKey, "AES"), new IvParameterSpec(iv));
        return cipher;
    }

    private byte[] sign(byte[] input) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
        return mac.doFinal(input);
    }

    public static String newSessionToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String hashToken(String token) {
        try {
            // Python's hash_token uses ASCII with errors="ignore".
            StringBuilder ascii = new StringBuilder();
            token.chars().filter(c -> c < 128).forEach(c -> ascii.append((char) c));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(ascii.toString().getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
