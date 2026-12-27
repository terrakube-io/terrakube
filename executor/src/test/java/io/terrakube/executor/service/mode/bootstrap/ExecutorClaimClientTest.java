package io.terrakube.executor.service.mode.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.terrakube.executor.service.mode.TerraformJob;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExecutorClaimClientTest {

    private HttpServer server;
    private String baseUrl;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void claimDecryptsEnvelopeToTerraformJobAcrossSequentialRequests() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/api/v1/internal/executor/claim", exchange -> {
            calls.incrementAndGet();
            JsonNode req = objectMapper.readTree(exchange.getRequestBody());
            String token = req.get("bootstrapToken").asText();
            String pubB64 = req.get("ephemeralPublicKey").asText();

            byte[] der = Base64.getDecoder().decode(pubB64);
            try {
                PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
                String payload = objectMapper.writeValueAsString(Map.of(
                        "organizationId", "org-1",
                        "workspaceId", "ws-1",
                        "jobId", "42",
                        "stepId", "step-1",
                        "workspaceToken", "ws-jwt-" + token,
                        "executorServiceToken", "svc-jwt-" + token,
                        "executorServiceTokenExpiresAtEpochSeconds", 1800000000L,
                        "useApiStorageStreaming", true));

                byte[] body = objectMapper.writeValueAsBytes(encrypt(payload, pub));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                exchange.close();
            }
        });

        WebClient.Builder sharedBuilder = WebClient.builder();
        ExecutorClaimClient client = new ExecutorClaimClient(baseUrl, sharedBuilder, objectMapper);

        TerraformJob first = client.claim("tkb_first_token_123456789012345678901234567890");
        TerraformJob second = client.claim("tkb_second_token_12345678901234567890123456789");

        assertThat(calls.get()).isEqualTo(2);
        assertThat(first.getJobId()).isEqualTo("42");
        assertThat(first.getWorkspaceToken()).isEqualTo("ws-jwt-tkb_first_token_123456789012345678901234567890");
        assertThat(first.getExecutorServiceToken()).isEqualTo("svc-jwt-tkb_first_token_123456789012345678901234567890");
        assertThat(first.isUseApiStorageStreaming()).isTrue();
        assertThat(second.getWorkspaceToken()).isEqualTo("ws-jwt-tkb_second_token_12345678901234567890123456789");
    }

    @Test
    void claimMaps401ToBootstrapClaimUnauthorizedException() {
        server.createContext("/api/v1/internal/executor/claim", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });

        ExecutorClaimClient client = new ExecutorClaimClient(baseUrl, WebClient.builder(), objectMapper);
        assertThatThrownBy(() -> client.claim("tkb_replayed_token_12345678901234567890123456789"))
                .isInstanceOf(ExecutorClaimClient.BootstrapClaimUnauthorizedException.class);
    }

    @Test
    void claimHandlesPayloadsLargerThanDefault256KiBWebClientBuffer() {
        String largePadding = "a".repeat(350 * 1024);
        server.createContext("/api/v1/internal/executor/claim", exchange -> {
            JsonNode req = objectMapper.readTree(exchange.getRequestBody());
            String pubB64 = req.get("ephemeralPublicKey").asText();

            byte[] der = Base64.getDecoder().decode(pubB64);
            try {
                PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
                String payload = objectMapper.writeValueAsString(Map.of(
                        "organizationId", "org-1",
                        "workspaceId", "ws-1",
                        "jobId", "99",
                        "stepId", "step-large",
                        "source", largePadding,
                        "workspaceToken", "ws-jwt-large",
                        "executorServiceToken", "svc-jwt-large",
                        "executorServiceTokenExpiresAtEpochSeconds", 1800000000L));

                byte[] body = objectMapper.writeValueAsBytes(encrypt(payload, pub));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                exchange.close();
            }
        });

        ExecutorClaimClient client = new ExecutorClaimClient(baseUrl, WebClient.builder(), objectMapper);
        TerraformJob claimed = client.claim("tkb_large_payload_12345678901234567890123456789");

        assertThat(claimed.getJobId()).isEqualTo("99");
        assertThat(claimed.getSource()).hasSize(350 * 1024);
    }

    private static ExecutorClaimClient.EncryptedEnvelope encrypt(String plaintext, PublicKey publicKey) throws Exception {
        KeyGenerator kg = KeyGenerator.getInstance("AES");
        kg.init(256);
        SecretKey aesKey = kg.generateKey();
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);

        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(128, iv));
        byte[] ct = aes.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

        Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
        rsa.init(Cipher.ENCRYPT_MODE, publicKey,
                new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        byte[] ek = rsa.doFinal(aesKey.getEncoded());

        return new ExecutorClaimClient.EncryptedEnvelope(
                Base64.getEncoder().encodeToString(ek),
                Base64.getEncoder().encodeToString(iv),
                Base64.getEncoder().encodeToString(ct));
    }
}
