package io.terrakube.api.plugin.security.encryption;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

@Service
public class EncryptionService {

    @Value("${io.terrakube.token.internal}")
    private String internalToken;

    private AesGcm cipher() throws NoSuchAlgorithmException {
        byte[] key = MessageDigest.getInstance("SHA-256").digest(internalToken.getBytes(StandardCharsets.UTF_8));
        return new AesGcm(new SecretKeySpec(key, "AES"));
    }

    public String encrypt(String value) {
        try {
            return cipher().encrypt(value);
        } catch (Exception e) {
            throw new IllegalStateException("Encryption failed", e);
        }
    }

    public String decrypt(String encryptedText) {
        try {
            var aes = cipher();
            try {
                return aes.decrypt(encryptedText);
            } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
                // Only existing internal-token callers support legacy Base36 values.
                String[] parts = encryptedText.split("/", -1);
                if (parts.length != 2 || !parts[0].matches("-?[0-9a-z]+") || !parts[1].matches("-?[0-9a-z]+")) {
                    throw e;
                }
                return aes.decrypt(new BigInteger(parts[0], 36).toByteArray(),
                        new BigInteger(parts[1], 36).toByteArray());
            }
        } catch (Exception e) {
            throw new IllegalStateException("Decryption failed", e);
        }
    }
}
