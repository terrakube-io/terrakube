package io.terrakube.api.plugin.http;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.netty.resources.ConnectionProvider;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReactorNettyWebClientFactoryTest {

    private HttpServer server;
    private ConnectionProvider connectionProvider;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/target", exchange -> {
            byte[] body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/client-port", exchange -> {
            byte[] body = String.valueOf(exchange.getRemoteAddress().getPort()).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/redirect-large-headers", exchange -> {
            exchange.getResponseHeaders().add("Location", "/target");
            exchange.getResponseHeaders().add("Content-Security-Policy", "connect-src " + "x".repeat(10_000));
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/redirect-oversized-headers", exchange -> {
            exchange.getResponseHeaders().add("Location", "/target");
            exchange.getResponseHeaders().add("Content-Security-Policy", "connect-src " + "x".repeat(40_000));
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (connectionProvider != null) {
            connectionProvider.disposeLater().block(Duration.ofSeconds(5));
        }
        server.stop(0);
        ReactorNettyWebClientFactory.maxIdleTime(ReactorNettyWebClientFactory.DEFAULT_MAX_IDLE_TIME);
    }

    private WebClient pooledClient(Duration maxIdleTime) {
        connectionProvider = ReactorNettyWebClientFactory.connectionProvider(maxIdleTime);
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(ReactorNettyWebClientFactory.httpClient(
                        connectionProvider, Duration.ofSeconds(5), Duration.ofSeconds(5))))
                .build();
    }

    private String clientPort(WebClient client) {
        return client.get()
                .uri("http://127.0.0.1:" + server.getAddress().getPort() + "/client-port")
                .retrieve()
                .bodyToMono(String.class)
                .block(Duration.ofSeconds(5));
    }

    @Test
    void defaultMaxHeaderSizeIs32KiB() {
        assertEquals(32 * 1024, ReactorNettyWebClientFactory.MAX_RESPONSE_HEADER_SIZE);
    }

    @Test
    void reusesAPooledConnectionThatIsStillFresh() throws InterruptedException {
        WebClient client = pooledClient(Duration.ofSeconds(5));

        String first = clientPort(client);
        Thread.sleep(100);

        assertEquals(first, clientPort(client));
    }

    @Test
    void opensANewConnectionOnceThePooledOneSatIdleTooLong() throws InterruptedException {
        WebClient client = pooledClient(Duration.ofMillis(200));

        String first = clientPort(client);
        Thread.sleep(1000);

        assertNotEquals(first, clientPort(client));
    }

    @Test
    void everyConnectorUsesTheSharedPoolWithTheConfiguredIdleTime() throws InterruptedException {
        ReactorNettyWebClientFactory.maxIdleTime(Duration.ofMillis(200));

        for (ReactorClientHttpConnector connector : List.of(
                ReactorNettyWebClientFactory.connector(),
                ReactorNettyWebClientFactory.redirectingConnector(Duration.ofSeconds(5)),
                ReactorNettyWebClientFactory.compressedConnector(Duration.ofSeconds(5)))) {
            WebClient client = WebClient.builder().clientConnector(connector).build();

            String first = clientPort(client);
            Thread.sleep(1000);

            assertNotEquals(first, clientPort(client));
        }
    }

    @Test
    void rejectsAMaxIdleTimeThatIsNotPositive() {
        assertThrows(IllegalArgumentException.class, () -> ReactorNettyWebClientFactory.maxIdleTime(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> ReactorNettyWebClientFactory.maxIdleTime(Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> ReactorNettyWebClientFactory.maxIdleTime(null));
    }

    @Test
    void connectorInstantiationsSucceed() {
        assertNotNull(ReactorNettyWebClientFactory.connector());
        assertNotNull(ReactorNettyWebClientFactory.connector(Duration.ofSeconds(10)));
        assertNotNull(ReactorNettyWebClientFactory.connector(Duration.ofSeconds(3), Duration.ofSeconds(10)));
        assertNotNull(ReactorNettyWebClientFactory.redirectingConnector(Duration.ofSeconds(10)));
        assertNotNull(ReactorNettyWebClientFactory.compressedConnector(Duration.ofSeconds(10)));
    }

    @Test
    void redirectingConnectorFollowsRedirectWithHeadersAbove8KiB() {
        WebClient client = WebClient.builder()
                .clientConnector(ReactorNettyWebClientFactory.redirectingConnector(Duration.ofSeconds(10)))
                .build();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/redirect-large-headers";
        String response = client.get()
                .uri(url)
                .retrieve()
                .bodyToMono(String.class)
                .block(Duration.ofSeconds(5));

        assertEquals("{\"status\":\"ok\"}", response);
    }

    @Test
    void redirectingConnectorRejectsHeadersExceedingConfiguredLimit() {
        WebClient client = WebClient.builder()
                .clientConnector(ReactorNettyWebClientFactory.redirectingConnector(Duration.ofSeconds(10)))
                .build();

        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/redirect-oversized-headers";
        WebClientRequestException ex = assertThrows(WebClientRequestException.class, () ->
                client.get()
                        .uri(url)
                        .retrieve()
                        .bodyToMono(String.class)
                        .block(Duration.ofSeconds(5))
        );

        assertTrue(ex.getMessage().contains("larger than") || ex.getMessage().contains("TooLongHttpHeaderException"));
    }
}
