package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * Hybrid RSA-OAEP (SHA-256) + AES-256-GCM envelope encryption so claimed {@link ExecutorContext}
 * payloads stay confidential even over plain internal HTTP.
 */
public final class EnvelopeCrypto {

    private static final String RSA_OAEP_TRANSFORMATION = "RSA/ECB/OAEPPadding";
    private static final OAEPParameterSpec OAEP_SHA256_PARAMS =
            new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int AES_KEY_BITS = 256;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int MIN_RSA_KEY_BITS = 2048;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    public record EncryptedEnvelope(String encryptedKey, String iv, String ciphertext) {
    }

    private EnvelopeCrypto() {
    }

    public static RSAPublicKey parseAndValidateRsaPublicKey(String encodedPublicKey) {
        if (encodedPublicKey == null || encodedPublicKey.isBlank()) {
            throw new IllegalArgumentException("ephemeralPublicKey is required");
        }
        String sanitized = encodedPublicKey
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] derBytes;
        try {
            derBytes = Base64.getDecoder().decode(sanitized);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid base64 ephemeralPublicKey", e);
        }
        try {
            PublicKey parsed = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(derBytes));
            if (!(parsed instanceof RSAPublicKey rsaKey)) {
                throw new IllegalArgumentException("ephemeralPublicKey must be an RSA key");
            }
            if (rsaKey.getModulus().bitLength() < MIN_RSA_KEY_BITS) {
                throw new IllegalArgumentException("ephemeralPublicKey must be at least " + MIN_RSA_KEY_BITS + " bits");
            }
            return rsaKey;
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Invalid RSA public key", e);
        }
    }

    public static EncryptedEnvelope encrypt(String plaintext, PublicKey publicKey) {
        if (plaintext == null) {
            throw new IllegalArgumentException("plaintext is required");
        }
        if (publicKey == null) {
            throw new IllegalArgumentException("publicKey is required");
        }
        try {
            KeyGenerator keyGen = KeyGenerator.getInstance("AES");
            keyGen.init(AES_KEY_BITS, SECURE_RANDOM);
            SecretKey aesKey = keyGen.generateKey();

            byte[] iv = new byte[GCM_IV_BYTES];
            SECURE_RANDOM.nextBytes(iv);

            Cipher aesCipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            aesCipher.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] ciphertext = aesCipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

            Cipher rsaCipher = Cipher.getInstance(RSA_OAEP_TRANSFORMATION);
            rsaCipher.init(Cipher.ENCRYPT_MODE, publicKey, OAEP_SHA256_PARAMS);
            byte[] wrappedKey = rsaCipher.doFinal(aesKey.getEncoded());

            Base64.Encoder encoder = Base64.getEncoder();
            return new EncryptedEnvelope(
                    encoder.encodeToString(wrappedKey),
                    encoder.encodeToString(iv),
                    encoder.encodeToString(ciphertext));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to encrypt payload envelope", e);
        }
    }

    public static String decrypt(EncryptedEnvelope envelope, PrivateKey privateKey) {
        if (envelope == null || envelope.encryptedKey() == null || envelope.iv() == null || envelope.ciphertext() == null) {
            throw new IllegalArgumentException("envelope fields are required");
        }
        if (privateKey == null) {
            throw new IllegalArgumentException("privateKey is required");
        }
        try {
            Base64.Decoder decoder = Base64.getDecoder();
            byte[] wrappedKey = decoder.decode(envelope.encryptedKey());
            byte[] iv = decoder.decode(envelope.iv());
            byte[] ciphertext = decoder.decode(envelope.ciphertext());

            Cipher rsaCipher = Cipher.getInstance(RSA_OAEP_TRANSFORMATION);
            rsaCipher.init(Cipher.DECRYPT_MODE, privateKey, OAEP_SHA256_PARAMS);
            byte[] aesKeyBytes = rsaCipher.doFinal(wrappedKey);

            SecretKey aesKey = new SecretKeySpec(aesKeyBytes, "AES");
            Cipher aesCipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            aesCipher.init(Cipher.DECRYPT_MODE, aesKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(aesCipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to decrypt payload envelope", e);
        }
    }
}
