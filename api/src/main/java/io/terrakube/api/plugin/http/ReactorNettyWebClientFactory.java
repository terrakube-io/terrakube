package io.terrakube.api.plugin.http;

import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientRequest;
import reactor.netty.http.client.HttpClientResponse;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;

/**
 * Creates Reactor Netty clients with the API's standard outbound transport limits.
 * Callers retain ownership of request-specific policies such as overall deadlines,
 * authentication headers, codecs, and retries.
 */
public final class ReactorNettyWebClientFactory {

    public static final Duration DEFAULT_RESPONSE_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    // GitHub release/redirect responses may carry large Content-Security-Policy headers
    // exceeding Reactor Netty's default 8 KiB header size limit (#3773).
    public static final int MAX_RESPONSE_HEADER_SIZE = 32 * 1024;
    // Close idle sockets before a load balancer, NAT or a Tomcat-hosted server (20s keep-alive by default)
    // drops them, so a request is never written to a connection the peer already reset (#4093).
    public static final Duration DEFAULT_MAX_IDLE_TIME = Duration.ofSeconds(15);

    private static Duration maxIdleTime = DEFAULT_MAX_IDLE_TIME;
    private static ConnectionProvider sharedConnectionProvider;

    private ReactorNettyWebClientFactory() {
    }

    public static ReactorClientHttpConnector connector() {
        return connector(DEFAULT_RESPONSE_TIMEOUT);
    }

    public static ReactorClientHttpConnector connector(Duration responseTimeout) {
        return new ReactorClientHttpConnector(httpClient(DEFAULT_CONNECT_TIMEOUT, responseTimeout));
    }

    public static ReactorClientHttpConnector connector(Duration connectTimeout, Duration responseTimeout) {
        return new ReactorClientHttpConnector(httpClient(connectTimeout, responseTimeout));
    }

    public static ReactorClientHttpConnector redirectingConnector(Duration responseTimeout) {
        return new ReactorClientHttpConnector(httpClient(DEFAULT_CONNECT_TIMEOUT, responseTimeout).followRedirect(true));
    }

    public static ReactorClientHttpConnector safeRedirectingConnector(
            Duration responseTimeout,
            BiPredicate<HttpClientRequest, HttpClientResponse> redirectPredicate) {
        return new ReactorClientHttpConnector(
                httpClient(DEFAULT_CONNECT_TIMEOUT, responseTimeout).followRedirect(redirectPredicate));
    }

    public static ReactorClientHttpConnector compressedConnector(Duration responseTimeout) {
        return new ReactorClientHttpConnector(httpClient(DEFAULT_CONNECT_TIMEOUT, responseTimeout).compress(true));
    }

    public static synchronized Duration maxIdleTime() {
        return maxIdleTime;
    }

    /**
     * Sets the idle time of the shared connection pool. Call it before any client is created: a change
     * starts a new pool for clients built afterwards, while clients already built keep the previous one.
     */
    public static synchronized void maxIdleTime(Duration maxIdleTime) {
        if (maxIdleTime == null || maxIdleTime.isNegative() || maxIdleTime.isZero()) {
            throw new IllegalArgumentException("maxIdleTime must be positive: " + maxIdleTime);
        }
        if (!maxIdleTime.equals(ReactorNettyWebClientFactory.maxIdleTime)) {
            ReactorNettyWebClientFactory.maxIdleTime = maxIdleTime;
            sharedConnectionProvider = null;
        }
    }

    static synchronized ConnectionProvider sharedConnectionProvider() {
        if (sharedConnectionProvider == null) {
            sharedConnectionProvider = connectionProvider(maxIdleTime);
        }
        return sharedConnectionProvider;
    }

    static ConnectionProvider connectionProvider(Duration maxIdleTime) {
        return ConnectionProvider.builder("terrakube-outbound")
                .maxIdleTime(maxIdleTime)
                .evictInBackground(maxIdleTime)
                .lifo()
                .build();
    }

    private static HttpClient httpClient(Duration connectTimeout, Duration responseTimeout) {
        return httpClient(sharedConnectionProvider(), connectTimeout, responseTimeout);
    }

    static HttpClient httpClient(ConnectionProvider connectionProvider, Duration connectTimeout, Duration responseTimeout) {
        return HttpClient.create(connectionProvider)
                .httpResponseDecoder(spec -> spec.maxHeaderSize(MAX_RESPONSE_HEADER_SIZE))
                .proxyWithSystemProperties()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) connectTimeout.toMillis())
                .responseTimeout(responseTimeout)
                .doOnConnected(connection -> connection
                        .addHandlerLast(new ReadTimeoutHandler(responseTimeout.toMillis(), TimeUnit.MILLISECONDS))
                        .addHandlerLast(new WriteTimeoutHandler(responseTimeout.toMillis(), TimeUnit.MILLISECONDS)));
    }
}
