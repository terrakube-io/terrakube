package io.terrakube.api.plugin.http;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.apache.hc.core5.http.ConnectionRequestTimeoutException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.GenericHttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.http.converter.SmartHttpMessageConverter;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.util.MimeTypeUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.github.tomakehurst.wiremock.WireMockServer;

import io.terrakube.api.plugin.importer.tfcloud.StateVersion;
import io.terrakube.api.plugin.importer.tfcloud.TagResponse;
import io.terrakube.api.plugin.importer.tfcloud.VariableResponse;
import io.terrakube.api.plugin.importer.tfcloud.VarsetListResponse;
import io.terrakube.api.plugin.importer.tfcloud.WorkspaceListResponse;

class RestClientFactoryTest {

    private static final Duration SHORT = Duration.ofMillis(300);

    private WireMockServer server;

    // Clients a test opened, closed after it so their pools and selector threads do not outlive it.
    private final List<AutoCloseable> openClients = new ArrayList<>();

    @BeforeEach
    void setUp() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
        server.stubFor(get(urlEqualTo("/redirect")).willReturn(aResponse().withStatus(302).withHeader("Location", "/final")));
        server.stubFor(post(urlEqualTo("/redirect")).willReturn(aResponse().withStatus(302).withHeader("Location", "/final")));
        server.stubFor(get(urlEqualTo("/final")).willReturn(aResponse().withStatus(200).withBody("final")));
    }

    @AfterEach
    void tearDown() throws Exception {
        server.stop();
        for (AutoCloseable openClient : openClients) {
            openClient.close();
        }
    }

    private HttpComponentsClientHttpRequestFactory systemHttpClient(Duration connectTimeout, Duration readTimeout) {
        HttpComponentsClientHttpRequestFactory requestFactory = RestClientFactory.systemHttpClient(connectTimeout, readTimeout);
        openClients.add(requestFactory::destroy);
        return requestFactory;
    }

    private String url(String path) {
        return "http://localhost:" + server.port() + path;
    }

    private RestClient client(ClientHttpRequestFactory requestFactory) {
        return RestClientFactory.builder(requestFactory).build();
    }

    @Test
    void noRedirectsNeverFollowsARedirect() {
        RestClient restClient = client(RestClientFactory.noRedirects());

        ResponseEntity<String> getResponse = restClient.get().uri(url("/redirect")).retrieve().toEntity(String.class);
        ResponseEntity<String> postResponse = restClient.post().uri(url("/redirect")).body("{}").retrieve()
                .toEntity(String.class);

        assertThat(getResponse.getStatusCode().value()).isEqualTo(302);
        assertThat(postResponse.getStatusCode().value()).isEqualTo(302);
        server.verify(0, getRequestedFor(urlEqualTo("/final")));
    }

    @Test
    void simpleFollowsRedirectsForGetOnly() {
        RestClient restClient = client(RestClientFactory.simple(SHORT, SHORT));

        ResponseEntity<String> getResponse = restClient.get().uri(url("/redirect")).retrieve().toEntity(String.class);
        assertThat(getResponse.getStatusCode().value()).isEqualTo(200);
        assertThat(getResponse.getBody()).isEqualTo("final");

        server.resetRequests();
        ResponseEntity<String> postResponse = restClient.post().uri(url("/redirect")).body("{}").retrieve()
                .toEntity(String.class);
        assertThat(postResponse.getStatusCode().value()).isEqualTo(302);
        server.verify(0, getRequestedFor(urlEqualTo("/final")));
    }

    @Test
    void systemHttpClientFollowsRedirects() {
        RestClient restClient = client(systemHttpClient(SHORT, SHORT));

        ResponseEntity<String> response = restClient.get().uri(url("/redirect")).retrieve().toEntity(String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isEqualTo("final");
    }

    @Test
    void readTimeoutApplies() {
        server.stubFor(get(urlEqualTo("/slow")).willReturn(aResponse().withStatus(200).withFixedDelay(5_000)));

        for (ClientHttpRequestFactory requestFactory : new ClientHttpRequestFactory[] {
                RestClientFactory.noRedirects(SHORT, SHORT),
                RestClientFactory.simple(SHORT, SHORT),
                systemHttpClient(SHORT, SHORT) }) {
            RestClient.ResponseSpec slow = client(requestFactory).get().uri(url("/slow")).retrieve();
            assertThatThrownBy(() -> slow.toEntity(String.class))
                    .isInstanceOf(ResourceAccessException.class);
        }
    }

    private ClientHttpRequestFactory[] allRequestFactories(Duration timeout) {
        java.net.http.HttpClient httpClient = java.net.http.HttpClient.newBuilder().connectTimeout(timeout).build();
        openClients.add(httpClient);
        JdkClientHttpRequestFactory jdk = new JdkClientHttpRequestFactory(httpClient);
        jdk.setReadTimeout(timeout);
        return new ClientHttpRequestFactory[] {
                RestClientFactory.noRedirects(timeout, timeout),
                RestClientFactory.simple(timeout, timeout),
                systemHttpClient(timeout, timeout),
                jdk };
    }

    private static ResponseEntity<String> send(RestClient restClient, HttpMethod method, String url) {
        RestClient.RequestBodySpec request = restClient.method(method).uri(url);
        if (method == HttpMethod.POST) {
            request.body("{}");
        }
        return request.retrieve().toEntity(String.class);
    }

    @Test
    void anIoFailureBeforeTheFirstBodyByteIsAResourceAccessExceptionOnEveryClient() throws Exception {
        // RestTemplate's classification: a failure while reading the status line or before the
        // first body byte is a ResourceAccessException ("I/O error on ..."). Without the response
        // head being read in execute(), RestClient reports both as "Error while extracting response".
        for (RawHttpTestServer.Response mode : new RawHttpTestServer.Response[] {
                RawHttpTestServer.Response.NONE, RawHttpTestServer.Response.HEADERS_WITHOUT_BODY }) {
            try (RawHttpTestServer stalled = RawHttpTestServer.start(mode)) {
                String stallUrl = stalled.url("/stall");
                for (ClientHttpRequestFactory requestFactory : allRequestFactories(SHORT)) {
                    RestClient restClient = client(requestFactory);
                    for (HttpMethod method : new HttpMethod[] { HttpMethod.GET, HttpMethod.POST }) {
                        assertThatThrownBy(() -> send(restClient, method, stallUrl))
                                .as("%s %s %s", mode, requestFactory.getClass().getName(), method)
                                .isInstanceOf(ResourceAccessException.class)
                                .hasMessageStartingWith("I/O error on " + method.name() + " request");
                    }
                }
            }
        }
    }

    @Test
    void anIoFailureInsideTheBodyStaysARestClientExceptionAsWithRestTemplate() throws Exception {
        try (RawHttpTestServer stalled = RawHttpTestServer.start(RawHttpTestServer.Response.PARTIAL_BODY)) {
            String stallUrl = stalled.url("/stall");
            for (ClientHttpRequestFactory requestFactory : allRequestFactories(SHORT)) {
                RestClient restClient = client(requestFactory);
                for (HttpMethod method : new HttpMethod[] { HttpMethod.GET, HttpMethod.POST }) {
                    assertThatThrownBy(() -> send(restClient, method, stallUrl))
                            .as("%s %s", requestFactory.getClass().getName(), method)
                            .isInstanceOf(RestClientException.class)
                            .isNotInstanceOf(ResourceAccessException.class)
                            .hasMessageStartingWith("Error while extracting response");
                }
            }
        }
    }

    @Test
    void anErrorStatusWhoseBodyStallsKeepsItsStatus() throws Exception {
        // RestTemplate's error handler read the error body and ignored an I/O failure there.
        try (RawHttpTestServer stalled = RawHttpTestServer.start(RawHttpTestServer.Response.ERROR_HEADERS_WITHOUT_BODY)) {
            String stallUrl = stalled.url("/stall");
            for (ClientHttpRequestFactory requestFactory : allRequestFactories(SHORT)) {
                RestClient restClient = client(requestFactory);
                for (HttpMethod method : new HttpMethod[] { HttpMethod.GET, HttpMethod.POST }) {
                    assertThatThrownBy(() -> send(restClient, method, stallUrl))
                            .as("%s %s", requestFactory.getClass().getName(), method)
                            .isInstanceOf(HttpClientErrorException.NotFound.class);
                }
            }
        }
    }

    @Test
    void uriTemplatesAreHandledLikeRestTemplate() {
        server.stubFor(get(anyUrl()).willReturn(aResponse().withStatus(200)));
        RestClient restClient = client(RestClientFactory.noRedirects());

        // An unresolved placeholder is rejected before anything is sent.
        RestClient.RequestHeadersUriSpec<?> get = restClient.get();
        String unresolved = url("/x/{{var.missing}}");
        assertThatThrownBy(() -> get.uri(unresolved))
                .isInstanceOf(IllegalArgumentException.class);
        server.verify(0, anyRequestedFor(anyUrl()));

        // Characters illegal in a query are encoded; an existing escape is encoded again.
        restClient.get().uri(url("/p?page[size]=50&q=a%20b")).retrieve().toEntity(String.class);
        server.verify(getRequestedFor(urlEqualTo("/p?page%5Bsize%5D=50&q=a%2520b")));
    }

    @Test
    void callerAcceptHeaderReplacesTheDefaultAccept() {
        server.stubFor(post(urlEqualTo("/echo")).willReturn(aResponse().withStatus(200)));
        RestClient restClient = client(RestClientFactory.noRedirects());

        restClient.post().uri(url("/echo"))
                .header("Accept", RestClientFactory.ACCEPT_FOR_STRING)
                .headers(headers -> headers.set("Accept", "application/vnd.custom+json"))
                .body("{}")
                .retrieve()
                .toEntity(String.class);

        server.verify(postRequestedFor(urlEqualTo("/echo"))
                .withHeader("Accept", equalTo("application/vnd.custom+json")));
    }

    @Test
    void aBodylessWritingRequestIsSentWithContentLengthZeroNotChunked() throws Exception {
        try (RawHttpTestServer target = RawHttpTestServer.start(RawHttpTestServer.Response.OK_EMPTY)) {
            for (ClientHttpRequestFactory requestFactory : allRequestFactories(Duration.ofSeconds(5))) {
                RestClient restClient = client(requestFactory);
                for (HttpMethod method : new HttpMethod[] { HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE }) {
                    RestClientFactory.bodyOrEmpty(restClient.method(method).uri(target.url("/empty")), method, null)
                            .retrieve()
                            .toEntity(String.class);

                    String request = target.takeRequest().toLowerCase(java.util.Locale.ROOT);
                    String label = requestFactory.getClass().getName() + " " + method;
                    assertThat(request).as(label).doesNotContain("transfer-encoding");
                    if (!(requestFactory instanceof JdkClientHttpRequestFactory) || method != HttpMethod.DELETE) {
                        // java.net.http sends a bodyless DELETE with no Content-Length at all, as it
                        // did under RestTemplate.
                        assertThat(request).as(label).contains("\r\ncontent-length: 0\r\n");
                    }
                }
            }
        }
    }

    @Test
    void aBodylessReadingRequestGetsNoContentLength() {
        for (HttpMethod method : new HttpMethod[] { HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS }) {
            RecordingRequestFactory requestFactory = new RecordingRequestFactory(new MockClientHttpResponse(new byte[0], 200));
            RestClientFactory.bodyOrEmpty(client(requestFactory).method(method).uri("http://localhost/read"), method, null)
                    .retrieve()
                    .toBodilessEntity();

            assertThat(requestFactory.request.getHeaders().getContentLength()).as(method.name()).isEqualTo(-1);
        }
    }

    @Test
    void aResponseWithoutABodyStreamIsReturnedAsIs() {
        ResponseEntity<Void> entity = client(new RecordingRequestFactory(new StubResponse(null, null)))
                .get().uri("http://localhost/none")
                .retrieve()
                .toBodilessEntity();

        assertThat(entity.getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void aFailureClosingTheResponseKeepsTheReadFailure() {
        IOException readFailure = new IOException("status line unreadable");
        IllegalStateException closeFailure = new IllegalStateException("close failed");
        RestClient.ResponseSpec spec = client(new RecordingRequestFactory(new StubResponse(readFailure, closeFailure)))
                .get().uri("http://localhost/fail")
                .retrieve();

        assertThatThrownBy(spec::toBodilessEntity)
                .isInstanceOf(ResourceAccessException.class)
                .hasCause(readFailure);
        assertThat(readFailure.getSuppressed()).containsExactly(closeFailure);
    }

    // A 200 response with no body stream, whose status read or close can be made to fail.
    private record StubResponse(IOException statusFailure, RuntimeException closeFailure) implements ClientHttpResponse {

        @Override
        public HttpStatusCode getStatusCode() throws IOException {
            if (statusFailure != null) {
                throw statusFailure;
            }
            return HttpStatusCode.valueOf(200);
        }

        @Override
        public String getStatusText() {
            return "OK";
        }

        @Override
        public HttpHeaders getHeaders() {
            return new HttpHeaders();
        }

        @Override
        public InputStream getBody() {
            return null;
        }

        @Override
        public void close() {
            if (closeFailure != null) {
                throw closeFailure;
            }
        }
    }

    // Hands RestClient a mock request that returns the given response and keeps it for inspection.
    private static final class RecordingRequestFactory implements ClientHttpRequestFactory {

        private final ClientHttpResponse response;
        private MockClientHttpRequest request;

        RecordingRequestFactory(ClientHttpResponse response) {
            this.response = response;
        }

        @Override
        public ClientHttpRequest createRequest(URI uri, HttpMethod httpMethod) {
            request = new MockClientHttpRequest(httpMethod, uri);
            request.setResponse(response);
            return request;
        }
    }

    @Test
    void bodyOrEmptyKeepsTheLengthOfARealBody() throws Exception {
        try (RawHttpTestServer target = RawHttpTestServer.start(RawHttpTestServer.Response.OK_EMPTY)) {
            RestClient restClient = client(RestClientFactory.noRedirects());

            RestClientFactory.bodyOrEmpty(restClient.post().uri(target.url("/body")), HttpMethod.POST, "{\"a\":1}")
                    .retrieve()
                    .toEntity(String.class);

            String request = target.takeRequest();
            assertThat(request).contains("\r\nContent-Length: 7\r\n").endsWith("\r\n\r\n{\"a\":1}");
        }
    }

    @Test
    void systemHttpClientFailsFastWhenItsPoolIsFull() throws Exception {
        HttpComponentsClientHttpRequestFactory requestFactory = RestClientFactory.systemHttpClient(
                SHORT, Duration.ofSeconds(60));
        RestClient restClient = client(requestFactory);
        ExecutorService executor = Executors.newFixedThreadPool(RestClientFactory.SYSTEM_CLIENT_MAX_CONNECTIONS_PER_ROUTE);
        try (RawHttpTestServer stalled = RawHttpTestServer.start(RawHttpTestServer.Response.NONE)) {
            for (int i = 0; i < RestClientFactory.SYSTEM_CLIENT_MAX_CONNECTIONS_PER_ROUTE; i++) {
                executor.submit(() -> restClient.get().uri(stalled.url("/hold")).retrieve().toEntity(String.class));
            }
            for (int i = 0; i < RestClientFactory.SYSTEM_CLIENT_MAX_CONNECTIONS_PER_ROUTE; i++) {
                stalled.takeRequest();
            }

            RestClient.ResponseSpec oneMore = restClient.get().uri(stalled.url("/one-more")).retrieve();
            long start = System.nanoTime();
            assertThatThrownBy(() -> oneMore.toEntity(String.class))
                    .isInstanceOf(ResourceAccessException.class)
                    .hasRootCauseInstanceOf(ConnectionRequestTimeoutException.class);
            Duration waited = Duration.ofNanos(System.nanoTime() - start);
            assertThat(waited).isGreaterThanOrEqualTo(RestClientFactory.SYSTEM_CLIENT_CONNECTION_REQUEST_TIMEOUT.minusMillis(500))
                    .isLessThan(RestClientFactory.SYSTEM_CLIENT_CONNECTION_REQUEST_TIMEOUT.plusSeconds(5));
        } finally {
            executor.shutdownNow();
            requestFactory.destroy();
        }
    }

    @Test
    void systemHttpClientCanBeClosed() throws Exception {
        server.stubFor(get(urlEqualTo("/ok")).willReturn(aResponse().withStatus(200)));
        HttpComponentsClientHttpRequestFactory requestFactory = RestClientFactory.systemHttpClient(SHORT, SHORT);
        RestClient restClient = client(requestFactory);
        assertThat(restClient.get().uri(url("/ok")).retrieve().toEntity(String.class).getStatusCode().value()).isEqualTo(200);

        requestFactory.destroy();

        RestClient.ResponseSpec afterClose = restClient.get().uri(url("/ok")).retrieve();
        assertThatThrownBy(() -> afterClose.toEntity(String.class))
                .hasStackTraceContaining("shut down");
    }

    @Test
    void acceptConstantsMatchTheDefaultClientConverters() {
        // The Accept that RestTemplate derived from the client message converters on the classpath
        // (its AcceptHeaderRequestCallback, recomputed here because RestTemplate is deprecated for
        // removal); a dependency change that alters it must be mirrored in the constants.
        Map<Class<?>, String> expected = new LinkedHashMap<>();
        expected.put(String.class, RestClientFactory.ACCEPT_FOR_STRING);
        expected.put(Resource.class, RestClientFactory.ACCEPT_FOR_RESOURCE);
        expected.put(WorkspaceListResponse.class, RestClientFactory.ACCEPT_FOR_JSON_OBJECT);
        expected.put(VarsetListResponse.class, RestClientFactory.ACCEPT_FOR_JSON_OBJECT);
        expected.put(VariableResponse.class, RestClientFactory.ACCEPT_FOR_JSON_OBJECT);
        expected.put(StateVersion.class, RestClientFactory.ACCEPT_FOR_JSON_OBJECT);
        expected.put(TagResponse.class, RestClientFactory.ACCEPT_FOR_JSON_OBJECT);

        HttpMessageConverters converters = HttpMessageConverters.forClient().registerDefaults().build();
        expected.forEach((responseType, accept) -> assertThat(acceptFor(converters, responseType))
                .as(responseType.getSimpleName())
                .isEqualTo(accept));
    }

    private static String acceptFor(HttpMessageConverters converters, Class<?> responseType) {
        List<MediaType> mediaTypes = new ArrayList<>();
        for (HttpMessageConverter<?> converter : converters) {
            if (canRead(converter, responseType)) {
                for (MediaType mediaType : converter.getSupportedMediaTypes(responseType)) {
                    MediaType accepted = mediaType.getCharset() != null
                            ? new MediaType(mediaType.getType(), mediaType.getSubtype())
                            : mediaType;
                    if (!mediaTypes.contains(accepted)) {
                        mediaTypes.add(accepted);
                    }
                }
            }
        }
        MimeTypeUtils.sortBySpecificity(mediaTypes);
        return MediaType.toString(mediaTypes);
    }

    private static boolean canRead(HttpMessageConverter<?> converter, Class<?> responseType) {
        if (converter instanceof GenericHttpMessageConverter<?> generic) {
            return generic.canRead(responseType, null, null);
        }
        if (converter instanceof SmartHttpMessageConverter<?> smart) {
            return smart.canRead(ResolvableType.forClass(responseType), null);
        }
        return converter.canRead(responseType, null);
    }
}
