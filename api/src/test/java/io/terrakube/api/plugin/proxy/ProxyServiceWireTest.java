package io.terrakube.api.plugin.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.RequestEntity;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.terrakube.api.plugin.http.RawHttpTestServer;
import io.terrakube.api.plugin.http.ReactorNettyWebClientFactory;
import io.terrakube.api.plugin.notification.NotificationProperties;
import io.terrakube.api.plugin.notification.sender.DestinationUrlValidator;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.repository.VariableRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.workspace.Workspace;

class ProxyServiceWireTest {

    private RawHttpTestServer target;
    private ProxyService proxyService;
    private UUID workspaceId;
    private HttpServer upstream;
    private PlatformTransactionManager transactions;
    private WorkspaceRepository workspaceRepository;
    private DestinationUrlValidator destinationValidator;
    private final SimpleTransactionStatus transaction = new SimpleTransactionStatus();

    @BeforeEach
    void setUp() throws Exception {
        target = RawHttpTestServer.start(RawHttpTestServer.Response.OK_EMPTY);
        workspaceRepository = mock(WorkspaceRepository.class);
        VariableRepository variableRepository = mock(VariableRepository.class);
        GlobalVarRepository globalVarRepository = mock(GlobalVarRepository.class);
        workspaceId = UUID.randomUUID();
        Workspace workspace = new Workspace();
        workspace.setOrganization(new Organization());
        when(workspaceRepository.findById(workspaceId)).thenReturn(Optional.of(workspace));
        when(globalVarRepository.findByOrganization(any())).thenReturn(List.of());
        when(variableRepository.findByWorkspace(any())).thenReturn(Optional.empty());
        // block-private-destinations off: the target runs on the loopback address.
        transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(transaction);
        destinationValidator = org.mockito.Mockito.spy(validator(false));
        proxyService = new ProxyService(workspaceRepository, mock(ProxyAccessService.class), variableRepository, globalVarRepository,
                destinationValidator, new ObjectMapper(), transactions,
                new ProxyTransport(1024, Duration.ofSeconds(5)), new ProxyRequestLimiter(1, 120, 12, 8, 240, 24));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (upstream != null) {
            upstream.stop(0);
        }
        target.close();
    }

    private String proxyBodyless(HttpMethod method) throws Exception {
        RequestEntity<String> incoming = new RequestEntity<>(method, URI.create("http://terrakube/proxy/v1"));

        ResponseEntity<String> response = proxyService.proxyRequest(incoming, target.url("/resource"), null, workspaceId);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return target.takeRequest();
    }

    @Test
    void aBodylessDeleteIsForwardedWithContentLengthZero() throws Exception {
        String request = proxyBodyless(HttpMethod.DELETE);

        assertThat(request).startsWith("DELETE /resource HTTP/1.1\r\n");
        assertThat(request.toLowerCase(Locale.ROOT))
                .contains("\r\ncontent-length: 0\r\n")
                .doesNotContain("transfer-encoding")
                .endsWith("\r\n\r\n");
    }

    @Test
    void aBodylessPostIsForwardedWithContentLengthZero() throws Exception {
        String request = proxyBodyless(HttpMethod.POST);

        assertThat(request).startsWith("POST /resource HTTP/1.1\r\n");
        assertThat(request.toLowerCase(Locale.ROOT))
                .contains("\r\ncontent-length: 0\r\n")
                .doesNotContain("transfer-encoding")
                .endsWith("\r\n\r\n");
    }

    @Test
    void aProxiedBodyIsForwardedWithItsLength() throws Exception {
        RequestEntity<String> incoming = new RequestEntity<>("{\"proxyBody\":\"{\\\"a\\\":1}\"}", HttpMethod.PUT,
                URI.create("http://terrakube/proxy/v1"));

        proxyService.proxyRequest(incoming, target.url("/resource"), null, workspaceId);

        String request = target.takeRequest();
        assertThat(request).startsWith("PUT /resource HTTP/1.1\r\n").endsWith("\r\n\r\n{\"a\":1}");
        assertThat(request.toLowerCase(Locale.ROOT)).contains("\r\ncontent-length: 7\r\n").doesNotContain("transfer-encoding");
    }

    private static DestinationUrlValidator validator(boolean blockPrivateNetworks) {
        NotificationProperties notificationProperties = new NotificationProperties();
        notificationProperties.getSsrf().setBlockPrivateNetworks(blockPrivateNetworks);
        return new DestinationUrlValidator(notificationProperties);
    }

    private String serve(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", handler);
        upstream.start();
        return "http://127.0.0.1:" + upstream.getAddress().getPort() + "/";
    }

    private ResponseEntity<String> get(String url) {
        return proxyService.proxyRequest(new RequestEntity<>(HttpMethod.GET, URI.create("http://localhost/proxy/v1")),
                url, null, workspaceId);
    }

    @Test
    void transactionFinishesBeforeDestinationValidationAndNetworkIo() throws Exception {
        proxyBodyless(HttpMethod.POST);
        var order = inOrder(workspaceRepository, transactions, destinationValidator);
        order.verify(transactions).getTransaction(org.mockito.ArgumentMatchers.argThat(def -> def.isReadOnly()));
        order.verify(workspaceRepository).findById(workspaceId);
        order.verify(transactions).commit(transaction);
        order.verify(destinationValidator).validate("proxy", target.url("/resource"));
    }

    @Test
    void exactlyAtLimitPreservesJsonCharsetStatusAndRequestHeaderIsolation() throws Exception {
        String text = "é".repeat(512);
        String url = serve(exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(201, 1024);
                exchange.getResponseBody().write(text.getBytes(StandardCharsets.UTF_8));
            }
        });
        assertThat(get(url)).isEqualTo(ResponseEntity.status(201).body(text));
        for (String header : List.of("first", "second")) {
            var request = new RequestEntity<String>(HttpMethod.GET, URI.create("http://localhost/proxy/v1"));
            proxyService.proxyRequest(request, target.url("/"), "{\"X-Test\":\"" + header + "\"}", workspaceId);
            assertThat(target.takeRequest().toLowerCase(Locale.ROOT)).containsOnlyOnce("x-test:")
                    .contains("x-test: " + header);
        }
    }

    @Test
    void rejectsOversizedFixedLengthAndChunkedResponsesIncludingErrors() throws Exception {
        String url = serve(exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                exchange.sendResponseHeaders(path.equals("/error") ? 400 : 200, path.equals("/fixed") ? 1025 : 0);
                exchange.getResponseBody().write(new byte[1025]);
            }
        });
        for (String path : List.of("fixed", "chunked", "error")) {
            assertThat(get(url + path)).isEqualTo(ResponseEntity.status(502).body("Proxy response too large"));
        }
    }

    @Test
    @Timeout(10)
    void oversizedStreamIsRejectedBeforeTheUpstreamFinishes() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        String url = serve(exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(new byte[1025]);
                exchange.getResponseBody().flush();
                release.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertThat(get(url).getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        } finally {
            release.countDown();
        }
        proxyBodyless(HttpMethod.POST);
    }

    @Test
    void limitCountsDecompressedBytes() throws Exception {
        String url = serve(exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                exchange.sendResponseHeaders(200, 0);
                try (var gzip = new GZIPOutputStream(exchange.getResponseBody())) {
                    gzip.write(new byte[2048]);
                }
            }
        });
        assertThat(get(url).getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
    }

    @Test
    @Timeout(8)
    void slowProgressCannotExtendDeadlineAndTheConnectionIsCancelled() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        String url = serve(exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                for (int i = 0; i < 150; i++) {
                    exchange.getResponseBody().write(65);
                    exchange.getResponseBody().flush();
                    Thread.sleep(30);
                }
            } catch (IOException disconnected) {
                closed.countDown();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        ProxyTransport transport = new ProxyTransport(1024, Duration.ofMillis(900));
        var limiter = new ProxyRequestLimiter(1, 120, 12, 1, 240, 24);
        assertThat(limiter.execute(workspaceId,
                () -> transport.forward(HttpMethod.GET, url, new HttpHeaders(), null)).getStatusCode())
                .isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        assertThat(closed.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(limiter.execute(workspaceId, () -> transport.forward(HttpMethod.GET,
                target.url("/after-timeout"), new HttpHeaders(), null)).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void redirectsAreReturnedWithoutFollowingAndErrorsStayGeneric() throws Exception {
        String url = serve(exchange -> {
            try (exchange) {
                if (exchange.getRequestURI().getPath().equals("/")) {
                    exchange.getResponseHeaders().set("Location", "/other");
                    exchange.sendResponseHeaders(302, -1);
                } else {
                    exchange.sendResponseHeaders(400, 0);
                    exchange.getResponseBody().write("private".getBytes(StandardCharsets.UTF_8));
                }
            }
        });
        assertThat(get(url).getStatusCode().value()).isEqualTo(302);
        assertThat(get(url + "other")).isEqualTo(ResponseEntity.internalServerError().body("Error forwarding request"));
    }

    @Test
    void aLongerDeadlineAlsoAppliesToTheNettyConnector() {
        Duration deadline = Duration.ofSeconds(60);
        try (var factory = mockStatic(ReactorNettyWebClientFactory.class, CALLS_REAL_METHODS)) {
            new ProxyTransport(1024, deadline);
            factory.verify(() -> ReactorNettyWebClientFactory.compressedConnector(deadline));
        }
    }

    @Test
    void refusesDisabledLimits() {
        assertThatIllegalArgumentException().isThrownBy(() -> new ProxyTransport(-1, Duration.ofSeconds(1)));
        assertThatIllegalArgumentException().isThrownBy(() -> new ProxyTransport(1, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new ProxyTransport(1, Duration.ofSeconds(-1)));
        assertThatIllegalArgumentException().isThrownBy(() -> new ProxyTransport(1, Duration.ZERO));
    }
}
