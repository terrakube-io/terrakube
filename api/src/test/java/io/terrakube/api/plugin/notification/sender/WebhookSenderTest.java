package io.terrakube.api.plugin.notification.sender;

import io.terrakube.api.plugin.notification.NotificationProperties;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.terrakube.api.plugin.http.RawHttpTestServer;
import io.terrakube.api.plugin.http.RestClientFactory;
import io.terrakube.api.plugin.notification.payload.HmacSigner;
import io.terrakube.api.rs.notification.NotificationChannelType;
import io.terrakube.api.rs.notification.NotificationConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookSenderTest {

    private WireMockServer wireMockServer;
    // block-private-destinations off: WireMock runs on localhost, which is a loopback address.
    private final WebhookSender sender = new WebhookSender(RestClientFactory.builder(RestClientFactory.noRedirects()).build(), validator(false));

    @BeforeEach
    void setUp() {
        wireMockServer = new WireMockServer(options().dynamicPort());
        wireMockServer.start();
    }

    @AfterEach
    void tearDown() {
        wireMockServer.stop();
    }

    private NotificationConfiguration configuration(String path, String secret) {
        NotificationConfiguration configuration = new NotificationConfiguration();
        configuration.setChannelType(NotificationChannelType.WEBHOOK);
        configuration.setDestinationUrl("http://localhost:" + wireMockServer.port() + path);
        configuration.setSigningSecret(secret);
        return configuration;
    }

    @Test
    void sendsUnsignedPayloadWhenNoSecretConfigured() {
        wireMockServer.stubFor(post(urlPathEqualTo("/hook"))
                .withHeader("Content-Type", equalTo("application/json"))
                .willReturn(aResponse().withStatus(200)));

        sender.send(configuration("/hook", null), "{\"a\":1}");

        wireMockServer.verify(postRequestedFor(urlPathEqualTo("/hook"))
                .withoutHeader("X-Terrakube-Signature"));
    }

    @Test
    void signsPayloadWhenSecretConfigured() {
        String payload = "{\"a\":1}";
        String expectedSignature = HmacSigner.sign("my-secret", payload);
        wireMockServer.stubFor(post(urlPathEqualTo("/hook"))
                .withHeader("X-Terrakube-Signature", equalTo(expectedSignature))
                .willReturn(aResponse().withStatus(200)));

        sender.send(configuration("/hook", "my-secret"), payload);

        wireMockServer.verify(postRequestedFor(urlPathEqualTo("/hook")));
    }

    @Test
    void throwsNotificationDeliveryExceptionOnNon2xxResponse() {
        wireMockServer.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse().withStatus(500)));

        assertThatThrownBy(() -> sender.send(configuration("/hook", null), "{}"))
                .isInstanceOf(NotificationDeliveryException.class);
    }

    @Test
    void serverErrorIsClassifiedAsRetryable() {
        wireMockServer.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse().withStatus(503)));

        NotificationDeliveryException e = catchDeliveryException();

        assertThat(e.isRetryable()).isTrue();
    }

    @Test
    void badRequestIsClassifiedAsTerminal() {
        wireMockServer.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse().withStatus(400)));

        NotificationDeliveryException e = catchDeliveryException();

        assertThat(e.isRetryable()).isFalse();
        assertThat(e.getRetryAfter()).isNull();
    }

    @Test
    void rateLimitedParsesHttpDateRetryAfterHeader() {
        ZonedDateTime target = ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(90).withNano(0);
        wireMockServer.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse().withStatus(429)
                .withHeader("Retry-After", target.format(DateTimeFormatter.RFC_1123_DATE_TIME))));

        NotificationDeliveryException e = catchDeliveryException();

        assertThat(e.isRetryable()).isTrue();
        assertThat(e.getRetryAfter()).isNotNull();
        assertThat(e.getRetryAfter().toSeconds()).isBetween(60L, 90L);
    }

    @Test
    void sendsTheExactPayloadBytesWithTheSignatureAndHeaders() {
        String payload = "{\"text\":\"caf\u00e9 \u2713\"}";
        wireMockServer.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse().withStatus(200)));

        sender.send(configuration("/hook", "my-secret"), payload);

        wireMockServer.verify(postRequestedFor(urlPathEqualTo("/hook"))
                .withHeader("Accept", equalTo(RestClientFactory.ACCEPT_FOR_STRING))
                .withHeader("Content-Type", equalTo("application/json"))
                .withHeader("X-Terrakube-Signature", equalTo(HmacSigner.sign("my-secret", payload)))
                .withRequestBody(binaryEqualTo(payload.getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void doesNotFollowARedirectFromTheDestination() {
        wireMockServer.stubFor(post(urlPathEqualTo("/hook"))
                .willReturn(aResponse().withStatus(302).withHeader("Location", "/internal")));

        NotificationDeliveryException e = catchDeliveryException();

        assertThat(e.getMessage()).contains("302");
        wireMockServer.verify(0, anyRequestedFor(urlPathEqualTo("/internal")));
    }

    @Test
    void aReadTimeoutIsClassifiedAsRetryable() {
        WebhookSender shortTimeoutSender = new WebhookSender(RestClientFactory.builder(
                RestClientFactory.noRedirects(Duration.ofMillis(500), Duration.ofMillis(500))).build(),
                validator(false));
        wireMockServer.stubFor(post(urlPathEqualTo("/hook")).willReturn(aResponse().withStatus(200).withFixedDelay(5_000)));

        // HttpURLConnection reads the status of a POST lazily; the timeout must still be reported
        // the way RestTemplate reported it, not as a response-extraction error.
        assertThatThrownBy(() -> shortTimeoutSender.send(configuration("/hook", null), "{}"))
                .isInstanceOfSatisfying(NotificationDeliveryException.class, e -> {
                    assertThat(e.isRetryable()).isTrue();
                    assertThat(e.getMessage()).startsWith("Failed to deliver Webhook notification: I/O error on POST request")
                            .endsWith("Read timed out");
                    assertThat(e.getCause()).isInstanceOf(ResourceAccessException.class);
                });
    }

    @Test
    void aMissingPayloadIsSentAsAnEmptyBodyWithContentLengthZero() throws Exception {
        try (RawHttpTestServer destination = RawHttpTestServer.start(RawHttpTestServer.Response.OK_EMPTY)) {
            NotificationConfiguration configuration = new NotificationConfiguration();
            configuration.setChannelType(NotificationChannelType.WEBHOOK);
            configuration.setDestinationUrl(destination.url("/hook"));

            sender.send(configuration, null);

            String request = destination.takeRequest();
            assertThat(request).startsWith("POST /hook HTTP/1.1\r\n").endsWith("\r\n\r\n");
            assertThat(request.toLowerCase(java.util.Locale.ROOT))
                    .contains("\r\ncontent-length: 0\r\n")
                    .doesNotContain("transfer-encoding");
        }
    }

    @Test
    void aConnectionFailureIsClassifiedAsRetryable() {
        NotificationConfiguration unreachable = configuration("/hook", null);
        wireMockServer.stop();

        assertThatThrownBy(() -> sender.send(unreachable, "{}"))
                .isInstanceOfSatisfying(NotificationDeliveryException.class, e -> assertThat(e.isRetryable()).isTrue());
    }

    private NotificationDeliveryException catchDeliveryException() {
        try {
            sender.send(configuration("/hook", null), "{}");
        } catch (NotificationDeliveryException e) {
            return e;
        }
        throw new AssertionError("expected NotificationDeliveryException to be thrown");
    }

    private static DestinationUrlValidator validator(boolean blockPrivateNetworks) {
        NotificationProperties notificationProperties = new NotificationProperties();
        notificationProperties.getSsrf().setBlockPrivateNetworks(blockPrivateNetworks);
        return new DestinationUrlValidator(notificationProperties);
    }
}
