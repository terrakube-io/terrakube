package io.terrakube.api.plugin.security.encryption;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/** Authenticated encryption shared by services with independent keys. */
public final class AesGcm {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private final SecretKey key;

    public AesGcm(SecretKey key) {
        this.key = key;
    }

    public String encrypt(String value) throws GeneralSecurityException {
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        byte[] ciphertext = crypt(Cipher.ENCRYPT_MODE, iv, value.getBytes(StandardCharsets.UTF_8));
        var encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString(iv) + "/" + encoder.encodeToString(ciphertext);
    }

    public String decrypt(String value) throws GeneralSecurityException {
        String[] parts = value.split("/", -1);
        if (parts.length != 2) throw new IllegalArgumentException("Invalid encrypted value");
        var decoder = Base64.getUrlDecoder();
        return decrypt(decoder.decode(parts[0]), decoder.decode(parts[1]));
    }

    String decrypt(byte[] iv, byte[] ciphertext) throws GeneralSecurityException {
        if (iv.length != IV_BYTES) throw new IllegalArgumentException("Invalid IV");
        return new String(crypt(Cipher.DECRYPT_MODE, iv, ciphertext), StandardCharsets.UTF_8);
    }

    private byte[] crypt(int mode, byte[] iv, byte[] input) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, iv));
        return cipher.doFinal(input);
    }
}
