package io.terrakube.executor.service.mode.bootstrap;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.executor.service.mode.TerraformJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.spec.MGF1ParameterSpec;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

/**
 * Claims a single-use staged {@link TerraformJob} from {@code POST /api/v1/internal/executor/claim}
 * using an in-memory ephemeral 2048-bit RSA keypair so payloads stay confidential over plain HTTP.
 */
@Slf4j
@Service
public class ExecutorClaimClient {

    private static final String RSA_OAEP_TRANSFORMATION = "RSA/ECB/OAEPPadding";
    private static final OAEPParameterSpec OAEP_SHA256_PARAMS =
            new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final int EPHEMERAL_RSA_BITS = 2048;
    private static final Duration CLAIM_TIMEOUT = Duration.ofSeconds(30);
    private static final int DEFAULT_MAX_IN_MEMORY_BYTES = 16 * 1024 * 1024;

    private final WebClient webClient;
    private final ObjectMapper objectMapper;

    public record EncryptedEnvelope(String encryptedKey, String iv, String ciphertext) {
    }

    public static class BootstrapClaimException extends RuntimeException {
        public BootstrapClaimException(String message) {
            super(message);
        }

        public BootstrapClaimException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class BootstrapClaimUnauthorizedException extends BootstrapClaimException {
        public BootstrapClaimUnauthorizedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @Autowired
    public ExecutorClaimClient(
            @Value("${io.terrakube.client.url}") String apiBaseUrl,
            ObjectProvider<WebClient.Builder> webClientBuilderProvider,
            ObjectProvider<ObjectMapper> objectMapperProvider,
            @Value("${io.terrakube.executor.bootstrap-auth.claim-max-in-memory-bytes:16777216}") int maxInMemoryBytes) {
        this(
                apiBaseUrl,
                webClientBuilderProvider.getIfAvailable(WebClient::builder),
                objectMapperProvider.getIfAvailable(ObjectMapper::new),
                maxInMemoryBytes);
    }

    public ExecutorClaimClient(String apiBaseUrl, WebClient.Builder webClientBuilder, ObjectMapper objectMapper) {
        this(apiBaseUrl, webClientBuilder, objectMapper, DEFAULT_MAX_IN_MEMORY_BYTES);
    }

    public ExecutorClaimClient(
            String apiBaseUrl,
            WebClient.Builder webClientBuilder,
            ObjectMapper objectMapper,
            int maxInMemoryBytes) {
        if (apiBaseUrl == null || apiBaseUrl.isBlank()) {
            throw new IllegalArgumentException("io.terrakube.client.url must not be blank");
        }
        if (maxInMemoryBytes <= 0) {
            throw new IllegalArgumentException("io.terrakube.executor.bootstrap-auth.claim-max-in-memory-bytes must be positive");
        }
        String normalizedBaseUrl = apiBaseUrl.endsWith("/")
                ? apiBaseUrl.substring(0, apiBaseUrl.length() - 1)
                : apiBaseUrl;
        WebClient.Builder builder = webClientBuilder != null ? webClientBuilder : WebClient.builder();
        this.webClient = builder.clone()
                .baseUrl(normalizedBaseUrl)
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(maxInMemoryBytes))
                .build();
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public TerraformJob claim(String bootstrapToken) {
        if (bootstrapToken == null || bootstrapToken.isBlank()) {
            throw new BootstrapClaimException("bootstrapToken is required");
        }
        KeyPair keyPair = generateEphemeralRsaKeyPair();
        String encodedPublicKey = Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());

        EncryptedEnvelope envelope;
        try {
            envelope = webClient.post()
                    .uri("/api/v1/internal/executor/claim")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of(
                            "bootstrapToken", bootstrapToken.trim(),
                            "ephemeralPublicKey", encodedPublicKey))
                    .retrieve()
                    .bodyToMono(EncryptedEnvelope.class)
                    .block(CLAIM_TIMEOUT);
        } catch (WebClientResponseException e) {
            if (e.getStatusCode() == HttpStatus.UNAUTHORIZED || e.getStatusCode() == HttpStatus.FORBIDDEN) {
                throw new BootstrapClaimUnauthorizedException(
                        "Bootstrap token rejected with HTTP " + e.getStatusCode().value(), e);
            }
            throw new BootstrapClaimException(
                    "Bootstrap claim failed with HTTP " + e.getStatusCode().value(), e);
        } catch (Exception e) {
            throw new BootstrapClaimException("Bootstrap claim request failed: " + e.getMessage(), e);
        }

        if (envelope == null) {
            throw new BootstrapClaimException("Empty response from bootstrap claim endpoint");
        }
        String decryptedJson = decryptEnvelope(envelope, keyPair.getPrivate());
        try {
            return objectMapper.readValue(decryptedJson, TerraformJob.class);
        } catch (Exception e) {
            throw new BootstrapClaimException("Failed to deserialize claimed TerraformJob", e);
        }
    }

    public static String decryptEnvelope(EncryptedEnvelope envelope, PrivateKey privateKey) {
        if (envelope == null || envelope.encryptedKey() == null || envelope.iv() == null || envelope.ciphertext() == null) {
            throw new BootstrapClaimException("Incomplete encrypted envelope from claim endpoint");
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
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new BootstrapClaimException("Failed to decrypt claimed payload envelope", e);
        }
    }

    private static KeyPair generateEphemeralRsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(EPHEMERAL_RSA_BITS);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new BootstrapClaimException("Failed to generate ephemeral RSA keypair", e);
        }
    }
}
