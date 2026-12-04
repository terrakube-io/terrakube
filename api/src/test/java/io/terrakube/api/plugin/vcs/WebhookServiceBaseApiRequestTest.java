package io.terrakube.api.plugin.vcs;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

import com.github.tomakehurst.wiremock.WireMockServer;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.plugin.http.RawHttpTestServer;
import io.terrakube.api.plugin.http.RestClientFactory;

class WebhookServiceBaseApiRequestTest {

    private static class TestableWebhookService extends WebhookServiceBase {
    }

    private WireMockServer server;
    private TestableWebhookService service;
    private Counter timeoutCounter;
    private HttpComponentsClientHttpRequestFactory requestFactory;

    @BeforeEach
    void setUp() {
        server = new WireMockServer(options().dynamicPort());
        server.start();
        WebhookHttpClientConfig config = new WebhookHttpClientConfig();
        timeoutCounter = config.webhookTimeoutCounter(new SimpleMeterRegistry());
        service = new TestableWebhookService();
        requestFactory = config.webhookRequestFactory(1, 1, 1, 4);
        service.setWebhookRestClient(config.webhookRestClient(requestFactory));
        ReflectionTestUtils.setField(service, "webhookTimeoutCounter", timeoutCounter);
    }

    @AfterEach
    void tearDown() throws Exception {
        server.stop();
        requestFactory.destroy();
    }

    private String url(String path) {
        return "http://localhost:" + server.port() + path;
    }

    @Test
    void sendsCallerHeadersAndBodyAndDefaultsTheContentType() {
        server.stubFor(post(urlEqualTo("/api")).willReturn(aResponse().withStatus(201).withBody("created")));
        HttpHeaders headers = new HttpHeaders();
        headers.set("Accept", "application/vnd.github+json");
        headers.set("Authorization", "Bearer token");

        var response = service.makeApiRequest(headers, "{\"a\":1}", url("/api"));

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(response.getBody()).isEqualTo("created");
        server.verify(postRequestedFor(urlEqualTo("/api"))
                .withHeader("Accept", equalTo("application/vnd.github+json"))
                .withHeader("Authorization", equalTo("Bearer token"))
                .withHeader("Content-Type", equalTo("application/json"))
                .withRequestBody(equalTo("{\"a\":1}")));
    }

    @Test
    void sendsTheConverterDerivedAcceptWhenTheCallerSetsNone() {
        server.stubFor(get(urlEqualTo("/api")).willReturn(aResponse().withStatus(200)));

        service.makeApiRequest(new HttpHeaders(), null, url("/api"), HttpMethod.GET);

        server.verify(getRequestedFor(urlEqualTo("/api"))
                .withHeader("Accept", equalTo(RestClientFactory.ACCEPT_FOR_STRING))
                .withoutHeader("Content-Type"));
    }

    @Test
    void aResponseTimeoutIsCountedAndRethrown() {
        server.stubFor(get(urlEqualTo("/slow")).willReturn(aResponse().withStatus(200).withFixedDelay(3_000)));

        HttpHeaders headers = new HttpHeaders();
        String slowUrl = url("/slow");
        assertThatThrownBy(() -> service.makeApiRequest(headers, null, slowUrl, HttpMethod.GET))
                .isInstanceOf(ResourceAccessException.class);
        assertThat(timeoutCounter.count()).isEqualTo(1.0);
    }

    @Test
    void anErrorStatusIsThrownWithItsBodyAndIsNotCounted() {
        server.stubFor(get(urlEqualTo("/missing")).willReturn(aResponse().withStatus(404).withBody("{\"message\":\"Not Found\"}")));

        assertThatThrownBy(() -> service.makeApiRequest(new HttpHeaders(), null, url("/missing"), HttpMethod.GET))
                .isInstanceOfSatisfying(HttpClientErrorException.NotFound.class,
                        e -> assertThat(e.getResponseBodyAsString()).isEqualTo("{\"message\":\"Not Found\"}"));
        assertThat(timeoutCounter.count()).isZero();
    }

    @Test
    void headersWithoutABodyAreCountedAsATimeout() throws Exception {
        try (RawHttpTestServer stalled = RawHttpTestServer.start(RawHttpTestServer.Response.HEADERS_WITHOUT_BODY)) {
            HttpHeaders headers = new HttpHeaders();
            String apiUrl = stalled.url("/api");
            assertThatThrownBy(() -> service.makeApiRequest(headers, null, apiUrl, HttpMethod.GET))
                    .isInstanceOf(ResourceAccessException.class);
        }
        assertThat(timeoutCounter.count()).isEqualTo(1.0);
    }

    @Test
    void aBodylessDeleteIsSentWithContentLengthZero() throws Exception {
        try (RawHttpTestServer target = RawHttpTestServer.start(RawHttpTestServer.Response.OK_EMPTY)) {
            service.makeApiRequest(new HttpHeaders(), null, target.url("/hooks/1"), HttpMethod.DELETE);

            String request = target.takeRequest();
            assertThat(request).startsWith("DELETE /hooks/1 HTTP/1.1\r\n").endsWith("\r\n\r\n");
            assertThat(request.toLowerCase(java.util.Locale.ROOT))
                    .contains("\r\ncontent-length: 0\r\n")
                    .doesNotContain("transfer-encoding");
        }
    }
}
