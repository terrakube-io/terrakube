package io.terrakube.api.plugin.vcs.provider.bitbucket;

import com.sun.net.httpserver.HttpServer;
import io.terrakube.api.plugin.http.ReactorNettyWebClientFactory;
import io.terrakube.api.plugin.vcs.provider.exception.TokenException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class BitbucketTokenServiceTest {

    private HttpServer server;
    private final List<Integer> clientPorts = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/site/oauth2/access_token", exchange -> {
            clientPorts.add(exchange.getRemoteAddress().getPort());
            byte[] body = "{\"access_token\":\"test-token\",\"token_type\":\"bearer\",\"expires_in\":7200,\"refresh_token\":\"test-refresh\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
        ReactorNettyWebClientFactory.maxIdleTime(ReactorNettyWebClientFactory.DEFAULT_MAX_IDLE_TIME);
    }

    @Test
    void doesNotReuseAConnectionThatSatIdlePastTheSharedMaxIdleTime() throws TokenException, InterruptedException {
        ReactorNettyWebClientFactory.maxIdleTime(Duration.ofMillis(200));
        BitbucketTokenService service = new BitbucketTokenService();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();

        BitBucketToken token = service.getAccessToken("client-id", "client-secret", "temp-code", null, endpoint);
        Thread.sleep(1000);
        service.refreshAccessToken("client-id", "client-secret", "test-refresh", endpoint);

        assertEquals("test-token", token.getAccess_token());
        assertEquals(2, clientPorts.size());
        assertNotEquals(clientPorts.get(0), clientPorts.get(1));
    }
}
