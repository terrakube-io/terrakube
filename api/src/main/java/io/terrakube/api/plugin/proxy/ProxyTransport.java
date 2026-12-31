package io.terrakube.api.plugin.proxy;

import io.netty.handler.timeout.TimeoutException;
import io.terrakube.api.plugin.http.ReactorNettyWebClientFactory;
import io.terrakube.api.plugin.http.RestClientFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.DefaultUriBuilderFactory;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

@Component
public class ProxyTransport {
    private final WebClient client;
    private final Duration deadline;

    public ProxyTransport(@Value("${io.terrakube.proxy.max-response-bytes:4194304}") int maxBytes,
            @Value("${io.terrakube.proxy.response-deadline:30s}") Duration deadline) {
        if (maxBytes <= 0 || deadline == null || deadline.isNegative() || deadline.isZero()) {
            throw new IllegalArgumentException("Proxy response limits must be positive");
        }
        this.deadline = deadline;
        DefaultUriBuilderFactory uris = new DefaultUriBuilderFactory();
        uris.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.URI_COMPONENT);
        // The non-redirecting connector decompresses before the byte-array decoder counts bytes.
        client = WebClient.builder()
                .clientConnector(ReactorNettyWebClientFactory.compressedConnector(deadline))
                .uriBuilderFactory(uris)
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(maxBytes))
                .build();
    }

    ResponseEntity<String> forward(HttpMethod method, String url, HttpHeaders headers, String body) {
        WebClient.RequestBodySpec request = client.method(method).uri(url)
                .header(HttpHeaders.ACCEPT, RestClientFactory.ACCEPT_FOR_STRING)
                .headers(out -> {
                    out.putAll(headers);
                    // Let the transport frame the actual body and negotiate compression.
                    out.remove(HttpHeaders.CONTENT_LENGTH);
                    out.remove(HttpHeaders.TRANSFER_ENCODING);
                    out.remove(HttpHeaders.ACCEPT_ENCODING);
                    out.remove(HttpHeaders.HOST);
                });
        if (body != null) {
            request.bodyValue(body);
        } else if (method == HttpMethod.POST || method == HttpMethod.PUT
                || method == HttpMethod.PATCH || method == HttpMethod.DELETE) {
            request.contentLength(0);
        }

        // One terminal value, so partial reads cannot restart the wall-clock deadline.
        return request.exchangeToMono(response -> {
            var status = response.statusCode();
            MediaType type = response.headers().contentType().orElse(MediaType.APPLICATION_OCTET_STREAM);
            var charset = type.getCharset() != null ? type.getCharset()
                    : MediaType.APPLICATION_JSON.isCompatibleWith(type) || type.getSubtype().endsWith("+json")
                    ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
            return response.bodyToMono(byte[].class).defaultIfEmpty(new byte[0]).map(bytes -> {
                // Preserve the generic error response without exposing upstream error bodies.
                if (status.isError()) {
                    return ResponseEntity.internalServerError().body("Error forwarding request");
                }
                return ResponseEntity.status(status).body(bytes.length == 0 ? null : new String(bytes, charset));
            });
        }).timeout(deadline)
                .onErrorResume(DataBufferLimitException.class, error -> Mono.just(
                        ResponseEntity.status(HttpStatus.BAD_GATEWAY).body("Proxy response too large")))
                .onErrorResume(ProxyTransport::timedOut, error -> Mono.just(
                        ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body("Proxy request timed out")))
                .block();
    }

    private static boolean timedOut(Throwable problem) {
        for (Throwable cause = problem; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.util.concurrent.TimeoutException || cause instanceof TimeoutException
                    || cause instanceof io.netty.channel.ConnectTimeoutException) {
                return true;
            }
        }
        return false;
    }
}
