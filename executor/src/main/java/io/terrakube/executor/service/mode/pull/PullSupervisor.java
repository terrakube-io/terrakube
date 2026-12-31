package io.terrakube.executor.service.mode.pull;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.security.SecureRandom;
import java.security.GeneralSecurityException;
import java.io.IOException;
import com.nimbusds.jose.JOSEException;

/** Runs separately from the Spring worker. Only the enrollment init container sees the enrollment Secret. */
@lombok.extern.slf4j.Slf4j
public final class PullSupervisor {
    private static final SecureRandom JITTER = new SecureRandom();
    static final Path BUS = Path.of("/run/terrakube-work");
    private static final Path IDENTITY = Path.of("/run/terrakube-id");
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder()
            .cookieHandler(new java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ORIGINAL_SERVER))
            .connectTimeout(Duration.ofSeconds(5)).build();
    private String csrfToken;
    private final URI endpoint;
    private PrivateKey key;
    private String runner;

    public PullSupervisor(String api) {
        endpoint = URI.create(api + "/executor/v1/");
        if (!"https".equals(endpoint.getScheme()) || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || endpoint.getQuery() != null || endpoint.getFragment() != null) throw new IllegalArgumentException("HTTPS required");
    }

    static KeyPair generate() throws java.security.NoSuchAlgorithmException {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    static void publish(Path file, String content) throws IOException {
        Path temp = Files.createTempFile(file.getParent(), "pending", ".tmp");
        Files.writeString(temp, content);
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    static String proof(PrivateKey key, String subject, String action, String argument) throws JOSEException {
        Instant now = Instant.now();
        var token = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), new JWTClaimsSet.Builder()
                .subject(subject).audience("terrakube-pull-v1").jwtID(UUID.randomUUID().toString())
                .issueTime(java.util.Date.from(now)).expirationTime(java.util.Date.from(now.plusSeconds(60)))
                .claim("action", action).claim("argument", argument).build());
        token.sign(new RSASSASigner(key));
        return token.serialize();
    }

    private HttpRequest.Builder protectedRequest(String path) throws IOException, InterruptedException {
        if (csrfToken == null) {
            var response = client.send(HttpRequest.newBuilder(endpoint.resolve("csrf"))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new IOException("Could not initialize CSRF protection");
            String token = json.readTree(response.body()).path("token").asText();
            if (token.isBlank()) throw new IOException("Missing CSRF token");
            csrfToken = token;
        }
        return HttpRequest.newBuilder(endpoint.resolve(path)).header("X-XSRF-TOKEN", csrfToken);
    }

    public void enroll() throws GeneralSecurityException, IOException, InterruptedException, JOSEException {
        Path pair = IDENTITY.resolve("key");
        if (!Files.exists(pair)) {
            var keys = generate();
            publish(pair, Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded()) + "\n"
                    + Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()));
        }
        loadKey();
        String pub = Files.readAllLines(pair).get(1);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                pub.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String request = json.writeValueAsString(Map.of("publicKey",pub,"proof",proof(key,hash,"register","")));
        var response = client.send(protectedRequest("register").timeout(Duration.ofSeconds(15))
                .header("Content-Type","application/json").header("X-Enrollment", Files.readString(
                        Path.of("/run/terrakube-enroll/token")).strip()).POST(HttpRequest.BodyPublishers.ofString(request)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IllegalStateException("Registration failed: " + response.statusCode());
        publish(IDENTITY.resolve("id"), UUID.fromString(json.readTree(response.body()).path("id").asText()).toString());
    }

    private void loadKey() throws GeneralSecurityException, IOException {
        byte[] pkcs8 = Base64.getDecoder().decode(Files.readAllLines(IDENTITY.resolve("key")).getFirst());
        key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
    }

    private HttpResponse<String> post(String action, String argument) throws IOException, InterruptedException, JOSEException {
        var response = client.send(protectedRequest("work/" + action).timeout(Duration.ofSeconds(40))
                .header("X-Runner", runner).header("X-Proof", proof(key, runner, action, argument))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 403) {
            csrfToken = null;
            throw new IOException("Refresh CSRF protection before retry");
        }
        return response;
    }

    public void supervise() throws GeneralSecurityException, IOException, InterruptedException, JOSEException {
        loadKey();
        runner = Files.readString(IDENTITY.resolve("id"));
        log.info("Pull runner {} ready", runner);
        while (!Thread.currentThread().isInterrupted()) {
            try {
                cycle();
            } catch (IOException _) {
                log.warn("Pull transport unavailable, retrying");
                Thread.sleep(JITTER.nextLong(2000, 6000));
            }
        }
    }

    private void cycle() throws IOException, InterruptedException, JOSEException {
        Path active = IDENTITY.resolve("active");
        if (Files.exists(active)) {
            report(active);
        } else {
            request(active);
        }
    }

    private void report(Path active) throws IOException, InterruptedException, JOSEException {
        String offer = Files.readString(active);
        Path done = BUS.resolve("done-" + offer);
        boolean finished = Files.exists(done);
        Path pulse = BUS.resolve("live-" + offer);
        Path activity = Files.exists(pulse) ? pulse : active;
        if (!finished && System.currentTimeMillis() - Files.getLastModifiedTime(activity).toMillis() > 30000) {
            throw new IllegalStateException("Worker lost, leaving assignment for reconciliation");
        }
        int status = post(finished ? "complete" : "heartbeat", offer).statusCode();
        if (status == 429 || status >= 500) {
            throw new IOException("Assignment report temporarily unavailable");
        }
        if (status != 200) {
            throw new IllegalStateException("Lost assignment ownership");
        }
        if (finished) {
            Files.delete(active);
            Files.deleteIfExists(pulse);
            Files.delete(done);
        } else Thread.sleep(10000);
    }

    private int lastPollStatus;
    private long retryMillis;

    long pollDelay(int status) {
        if (status == 200 || status == 204) {
            if (lastPollStatus != 0) log.info("Pull polling resumed");
            lastPollStatus = 0;
            retryMillis = 0;
            return 0;
        }
        if (lastPollStatus != status) {
            log.warn("Pull poll returned HTTP {}. Check runner authorization, drain state and active leases", status);
            lastPollStatus = status;
            retryMillis = 0;
        }
        retryMillis = Math.min(60000, Math.max(5000, retryMillis * 2));
        return retryMillis;
    }

    private void request(Path active) throws IOException, InterruptedException, JOSEException {
        Path ready = BUS.resolve("ready");
        if (!Files.exists(ready)) {
            Thread.sleep(500);
            return;
        }
        if (!Files.isRegularFile(ready, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.size(ready) > 1024) {
            throw new IllegalStateException("Invalid worker response key");
        }
        String worker = Files.readString(ready);
        var response = post("request", worker);
        long delay = pollDelay(response.statusCode());
        if (response.statusCode() != 200) {
            if (delay > 0) Thread.sleep(delay + JITTER.nextLong(1000));
            return;
        }
        String offer = UUID.fromString(json.readTree(response.body()).path("assignmentId").asText()).toString();
        if (!worker.equals(Files.readString(ready))) return;
        var claim = post("claim", offer);
        if (claim.statusCode() != 200) return;
        publish(active, offer);
        publish(BUS.resolve("context"), claim.body());
        publish(BUS.resolve("start"), offer);
    }
}
