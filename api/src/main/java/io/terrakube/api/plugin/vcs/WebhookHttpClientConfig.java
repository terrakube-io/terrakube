package io.terrakube.api.plugin.vcs;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;

import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.DefaultRedirectStrategy;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.terrakube.api.plugin.http.RestClientFactory;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Configuration
public class WebhookHttpClientConfig {

    // A fresh HTTP client (new HttpComponentsClientHttpRequestFactory()) per call (the previous
    // behavior of WebhookServiceBase.makeApiRequest) opens a brand-new TCP+TLS connection for every
    // GitHub/GitLab/Azure DevOps API call, with no cap on how many can be open at once. This pools
    // and reuses connections instead, and caps concurrent connections per target host
    // (setMaxConnPerRoute) at the workspace-fanout concurrency (Task 3's
    // io.terrakube.webhook.workspace-fanout.concurrency) - that's the actual ceiling on how many of
    // these calls run at once for a single delivery, so the connection pool shouldn't allow more
    // concurrency than the caller can ever produce. setMaxConnTotal is looser (5x) to allow for
    // multiple different target hosts (self-hosted GitHub Enterprise, GitLab, Azure DevOps, and any
    // number of distinct repos) without being unbounded.
    //
    // The request factory is a bean of its own so Spring calls its destroy() on shutdown, which
    // closes the client and its pool. Proxy and TLS settings come from system properties
    // (-Dhttps.proxyHost, -Dhttp.nonProxyHosts, ...), as they did for the per-call client.
    @Bean(name = "webhookRequestFactory", destroyMethod = "destroy")
    public HttpComponentsClientHttpRequestFactory webhookRequestFactory(WebhookProperties webhookProperties) {
        WebhookProperties.Dispatch.Http http = webhookProperties.getDispatch().getHttp();
        return webhookRequestFactory(
                http.getConnectTimeoutSeconds(),
                http.getResponseTimeoutSeconds(),
                http.getConnectionRequestTimeoutSeconds(),
                webhookProperties.getWorkspaceFanout().getConcurrency());
    }

    public HttpComponentsClientHttpRequestFactory webhookRequestFactory(
            long connectTimeoutSeconds,
            long responseTimeoutSeconds,
            long connectionRequestTimeoutSeconds,
            int maxConnectionsPerRoute) {
        PoolingHttpClientConnectionManager connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
                .useSystemProperties()
                .setMaxConnTotal(maxConnectionsPerRoute * 5)
                .setMaxConnPerRoute(maxConnectionsPerRoute)
                .setDefaultConnectionConfig(RestClientFactory.connectionConfig(
                        Duration.ofSeconds(connectTimeoutSeconds), Duration.ofSeconds(responseTimeoutSeconds)))
                .build();

        RequestConfig requestConfig = RequestConfig.custom()
                .setResponseTimeout(Timeout.ofSeconds(responseTimeoutSeconds))
                .setConnectionRequestTimeout(Timeout.ofSeconds(connectionRequestTimeoutSeconds))
                .build();

        CloseableHttpClient httpClient = HttpClients.custom()
                .useSystemProperties()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .setRedirectStrategy(new SameOriginRedirectStrategy())
                .build();

        return new HttpComponentsClientHttpRequestFactory(httpClient);
    }

    @Bean("webhookRestClient")
    public RestClient webhookRestClient(
            @Qualifier("webhookRequestFactory") HttpComponentsClientHttpRequestFactory webhookRequestFactory) {
        return RestClientFactory.builder(webhookRequestFactory).build();
    }

    /**
     * Redirect strategy that allows same-origin redirects and same-host http-to-https
     * upgrades, while refusing cross-host redirects and https-to-http downgrades.
     */
    public static class SameOriginRedirectStrategy extends DefaultRedirectStrategy {

        @Override
        public boolean isRedirectAllowed(HttpHost currentTarget, HttpHost newTarget, HttpRequest request,
                HttpContext context) {
            if (currentTarget == null || newTarget == null) {
                return false;
            }
            try {
                URI currentUri = new URI(currentTarget.toURI());
                URI newUri = new URI(newTarget.toURI());
                if (VcsApiUrlValidator.isSameOrigin(currentUri, newUri)) {
                    return super.isRedirectAllowed(currentTarget, newTarget, request, context);
                }
                if (isSameHostHttpsUpgrade(currentUri, newUri)) {
                    return true;
                }
                log.warn("Blocked cross-origin redirect from {} to {}",
                        currentTarget.getHostName(), newTarget.getHostName());
                return false;
            } catch (URISyntaxException _) {
                return false;
            }
        }

        private static boolean isSameHostHttpsUpgrade(URI currentUri, URI newUri) {
            if (!"http".equalsIgnoreCase(currentUri.getScheme())
                    || !"https".equalsIgnoreCase(newUri.getScheme())) {
                return false;
            }
            if (currentUri.getHost() == null || newUri.getHost() == null
                    || !currentUri.getHost().equalsIgnoreCase(newUri.getHost())) {
                return false;
            }
            return VcsApiUrlValidator.effectivePort(currentUri) == 80
                    && VcsApiUrlValidator.effectivePort(newUri) == 443;
        }
    }

    @Bean
    public Counter webhookTimeoutCounter(MeterRegistry meterRegistry) {
        return Counter.builder("webhook.http.timeout.count")
                .description("GitHub/GitLab/Azure DevOps API calls that failed with a connection, response, or "
                        + "connection-pool-acquisition timeout (or any other low-level I/O failure Spring wraps "
                        + "the same way)")
                .register(meterRegistry);
    }
}
