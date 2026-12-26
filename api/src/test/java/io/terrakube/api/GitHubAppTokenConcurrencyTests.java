package io.terrakube.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.terrakube.api.plugin.vcs.provider.github.GitHubTokenService;
import io.terrakube.api.repository.GitHubAppTokenRepository;
import io.terrakube.api.rs.vcs.GitHubAppToken;
import io.terrakube.api.rs.vcs.Vcs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class GitHubAppTokenConcurrencyTests extends ServerApplicationTests {

    private static final String OWNER = "acme";

    @Autowired
    GitHubTokenService gitHubTokenService;

    @Autowired
    GitHubAppTokenRepository gitHubAppTokenRepository;

    @Autowired
    PlatformTransactionManager transactionManager;

    private final String appId = UUID.randomUUID().toString();
    // Answers the installation lookups only once both callers have missed the cached row.
    private final CyclicBarrier bothMissed = new CyclicBarrier(2);
    private ExecutorService threads;
    private HttpServer gitHub;

    @BeforeEach
    void startGitHub() throws IOException {
        threads = Executors.newCachedThreadPool();
        gitHub = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        gitHub.setExecutor(threads);
        gitHub.createContext("/repos/", exchange -> {
            try {
                bothMissed.await(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IOException(e);
            }
            respond(exchange, 200, "{\"id\":\"98765\"}");
        });
        gitHub.createContext("/app/installations/", exchange -> respond(exchange, 201,
                "{\"token\":\"ghs_token\",\"expires_at\":\"" + Instant.now().plus(1, ChronoUnit.HOURS) + "\"}"));
        gitHub.start();
    }

    @AfterEach
    void stopGitHub() {
        gitHub.stop(0);
        threads.shutdownNow();
        gitHubAppTokenRepository.deleteAll(savedTokens());
    }

    @Test
    void concurrentFirstRequestsForAnOwnerShareOneRow() throws Exception {
        Vcs vcs = gitHubAppVcs();

        Future<GitHubAppToken> first = threads.submit(() -> requestTokenInTransaction(vcs, "first"));
        Future<GitHubAppToken> second = threads.submit(() -> requestTokenInTransaction(vcs, "second"));
        UUID firstId = first.get(30, TimeUnit.SECONDS).getId();
        UUID secondId = second.get(30, TimeUnit.SECONDS).getId();

        assertThat(savedTokens()).extracting(GitHubAppToken::getId).containsExactly(firstId);
        assertThat(secondId).isEqualTo(firstId);
        assertThat(gitHubTokenService.getAccessToken(vcs, new String[] {OWNER, "third"})).isEqualTo("ghs_token");
    }

    private GitHubAppToken requestTokenInTransaction(Vcs vcs, String repository) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            try {
                return gitHubTokenService.getGitHubAppToken(vcs, new String[] {OWNER, repository});
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private List<GitHubAppToken> savedTokens() {
        return gitHubAppTokenRepository.findAll().stream().filter(token -> appId.equals(token.getAppId())).toList();
    }

    private Vcs gitHubAppVcs() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        Vcs vcs = new Vcs();
        vcs.setId(UUID.randomUUID());
        vcs.setClientId(appId);
        vcs.setApiUrl("http://localhost:" + gitHub.getAddress().getPort());
        vcs.setPrivateKey(Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded()));
        return vcs;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (exchange) {
            exchange.getResponseBody().write(bytes);
        }
    }
}
