package io.terrakube.api.plugin.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.StreamingHttpOutputMessage;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.DefaultUriBuilderFactory;

/**
 * Creates blocking {@link RestClient}s with the API's outbound defaults. Each caller builds its
 * client once and keeps it; the request factory decides the redirect policy, so pick the one that
 * matches the destination's trust level.
 */
public final class RestClientFactory {

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(30);

    // Pool for systemHttpClient(..). Before, each call built its own client, so concurrent calls never
    // waited for one another; these limits keep that true for any realistic number of concurrent UI
    // requests, and a caller that still finds the pool full fails after a few seconds instead of
    // queueing behind HttpClient's 3-minute default.
    public static final int SYSTEM_CLIENT_MAX_CONNECTIONS_PER_ROUTE = 20;
    public static final int SYSTEM_CLIENT_MAX_CONNECTIONS_TOTAL = 50;
    public static final Duration SYSTEM_CLIENT_CONNECTION_REQUEST_TIMEOUT = Duration.ofSeconds(5);

    // RestTemplate derived an Accept header from its message converters for the response type, and
    // RestClient sends none of its own. Call sites that never set Accept themselves send these
    // values so the request a destination sees stays the same.
    public static final String ACCEPT_FOR_STRING = "text/plain, application/json, application/yaml, "
            + "application/xml, text/xml, application/*+json, application/*+xml, */*";
    public static final String ACCEPT_FOR_RESOURCE = "application/json, application/yaml, application/xml, "
            + "text/xml, application/*+json, application/*+xml, */*";
    public static final String ACCEPT_FOR_JSON_OBJECT = "application/json, application/yaml, application/xml, "
            + "text/xml, application/*+json, application/*+xml";

    private static final Set<HttpMethod> BODY_METHODS =
            Set.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE);

    private RestClientFactory() {
    }

    public static RestClient.Builder builder(ClientHttpRequestFactory requestFactory) {
        // RestTemplate's URI handling: expand the template, then encode only characters that are
        // illegal in each URI component. RestClient's default mode encodes the template first,
        // which turns an unresolved "{{var.x}}" into a literal path instead of rejecting it.
        DefaultUriBuilderFactory uriBuilderFactory = new DefaultUriBuilderFactory();
        uriBuilderFactory.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.URI_COMPONENT);
        return RestClient.builder()
                .requestFactory(readingResponseHeadOnExecute(requestFactory))
                .uriBuilderFactory(uriBuilderFactory);
    }

    /**
     * Sets the request body or, for a request without one, {@code Content-Length: 0} as RestTemplate
     * did. Without that header HttpURLConnection sends a bodyless POST/PUT/DELETE with chunked
     * transfer encoding, which some servers reject (411). Call it after the caller's headers are set;
     * a Content-Length the caller set is kept. The header is only added when there is no body, so it
     * never replaces the length a message converter computes for a real one, and only for methods that
     * can carry a body: GET, HEAD, OPTIONS and TRACE requests get none.
     */
    public static RestClient.RequestBodySpec bodyOrEmpty(RestClient.RequestBodySpec request, HttpMethod method,
            Object body) {
        if (body != null) {
            return request.body(body);
        }
        if (!BODY_METHODS.contains(method)) {
            return request;
        }
        return request.headers(headers -> {
            if (headers.getContentLength() < 0) {
                headers.setContentLength(0);
            }
        });
    }

    public static ClientHttpRequestFactory noRedirects() {
        return noRedirects(DEFAULT_CONNECT_TIMEOUT, DEFAULT_READ_TIMEOUT);
    }

    public static ClientHttpRequestFactory noRedirects(Duration connectTimeout, Duration readTimeout) {
        // Destination URLs are validated against private/loopback/link-local/reserved ranges
        // before every send (see DestinationUrlValidator), but that check only ever looks at the
        // configured URL's host - a 3xx response from an allowed public host would otherwise be
        // followed transparently (HttpURLConnection's instance-follow-redirects defaults to true),
        // letting an attacker-controlled or compromised destination redirect the request to an
        // internal address after validation has already passed. Disabling redirects here closes
        // that bypass; a webhook destination has no legitimate reason to redirect.
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
                super.prepareConnection(connection, httpMethod);
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    /**
     * {@link HttpURLConnection} with its default redirect handling: GET requests follow redirects
     * within the same protocol, other methods do not follow them.
     */
    public static ClientHttpRequestFactory simple(Duration connectTimeout, Duration readTimeout) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    /**
     * Apache HttpClient configured from system properties (proxy, TLS), the same client
     * {@code new HttpComponentsClientHttpRequestFactory()} creates, with its default redirect
     * handling (follows redirects), explicit connect and response timeouts, and a bounded pool. The
     * caller owns the returned factory and should {@code destroy()} it on shutdown.
     */
    public static HttpComponentsClientHttpRequestFactory systemHttpClient(Duration connectTimeout, Duration readTimeout) {
        HttpComponentsClientHttpRequestFactory factory = new HttpComponentsClientHttpRequestFactory(HttpClients.custom()
                .useSystemProperties()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        .useSystemProperties()
                        .setMaxConnPerRoute(SYSTEM_CLIENT_MAX_CONNECTIONS_PER_ROUTE)
                        .setMaxConnTotal(SYSTEM_CLIENT_MAX_CONNECTIONS_TOTAL)
                        .setDefaultConnectionConfig(connectionConfig(connectTimeout, readTimeout))
                        .build())
                .build());
        factory.setConnectionRequestTimeout(SYSTEM_CLIENT_CONNECTION_REQUEST_TIMEOUT);
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    /**
     * Apache HttpClient connection settings: the connect timeout, which also bounds the TLS
     * handshake, and a socket timeout as the default for reads on a connection outside a request
     * that sets its own response timeout, so no read on a pooled connection is ever unbounded.
     */
    public static ConnectionConfig connectionConfig(Duration connectTimeout, Duration socketTimeout) {
        return ConnectionConfig.custom()
                .setConnectTimeout(Timeout.of(connectTimeout))
                .setSocketTimeout(Timeout.of(socketTimeout))
                .build();
    }

    // RestTemplate read the status line and the first body byte before extracting the response, so
    // a timeout or reset at that point surfaced as ResourceAccessException ("I/O error on POST request
    // for ...: Read timed out"). RestClient makes both reads later, inside its response extraction,
    // and reports the same failure as a plain RestClientException ("Error while extracting response
    // ..."). That happens for HttpURLConnection requests that send a body (the status line is read
    // lazily) and on every client when the headers arrive but the body does not. Doing those two
    // reads in execute() makes RestClient wrap the IOException exactly as RestTemplate did. A failure
    // later in the body is a RestClientException with both clients.
    private static ClientHttpRequestFactory readingResponseHeadOnExecute(ClientHttpRequestFactory delegate) {
        return (uri, httpMethod) -> {
            ClientHttpRequest request = delegate.createRequest(uri, httpMethod);
            return request instanceof StreamingHttpOutputMessage
                    ? new StreamingResponseHeadReadingRequest(request)
                    : new ResponseHeadReadingRequest(request);
        };
    }

    private static class ResponseHeadReadingRequest implements ClientHttpRequest {

        protected final ClientHttpRequest delegate;

        ResponseHeadReadingRequest(ClientHttpRequest delegate) {
            this.delegate = delegate;
        }

        @Override
        public HttpMethod getMethod() {
            return delegate.getMethod();
        }

        @Override
        public URI getURI() {
            return delegate.getURI();
        }

        @Override
        public Map<String, Object> getAttributes() {
            return delegate.getAttributes();
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }

        @Override
        public OutputStream getBody() throws IOException {
            return delegate.getBody();
        }

        @Override
        public ClientHttpResponse execute() throws IOException {
            ClientHttpResponse response = delegate.execute();
            try {
                return new ResponseWithReadHead(response);
            } catch (IOException | RuntimeException ex) {
                try {
                    response.close();
                } catch (RuntimeException closeEx) {
                    ex.addSuppressed(closeEx);
                }
                throw ex;
            }
        }
    }

    private static final class StreamingResponseHeadReadingRequest extends ResponseHeadReadingRequest
            implements StreamingHttpOutputMessage {

        StreamingResponseHeadReadingRequest(ClientHttpRequest delegate) {
            super(delegate);
        }

        @Override
        public void setBody(Body body) {
            ((StreamingHttpOutputMessage) delegate).setBody(body);
        }

        @Override
        public void setBody(byte[] body) throws IOException {
            ((StreamingHttpOutputMessage) delegate).setBody(body);
        }
    }

    private static final class ResponseWithReadHead implements ClientHttpResponse {

        private final ClientHttpResponse delegate;
        private final HttpStatusCode statusCode;
        private final InputStream body;

        ResponseWithReadHead(ClientHttpResponse delegate) throws IOException {
            this.delegate = delegate;
            this.statusCode = delegate.getStatusCode();
            this.body = mayHaveBody(statusCode, delegate.getHeaders()) ? peekFirstByte(delegate.getBody()) : null;
        }

        // RestTemplate peeked only at a body it was about to extract: an error status went to the
        // error handler first, which reads the body and ignores an I/O failure. The rest is the rule
        // of RestTemplate's MessageBodyClientHttpResponseWrapper.hasMessageBody().
        private static boolean mayHaveBody(HttpStatusCode statusCode, HttpHeaders headers) {
            if (statusCode.isError() || statusCode.is1xxInformational() || statusCode.value() == 204
                    || statusCode.value() == 304) {
                return false;
            }
            return headers.getContentLength() != 0;
        }

        private static InputStream peekFirstByte(InputStream body) throws IOException {
            if (body == null) {
                return null;
            }
            PushbackInputStream pushback = new PushbackInputStream(body, 1);
            int first = pushback.read();
            if (first != -1) {
                pushback.unread(first);
            }
            return pushback;
        }

        @Override
        public HttpStatusCode getStatusCode() {
            return statusCode;
        }

        @Override
        public String getStatusText() throws IOException {
            return delegate.getStatusText();
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }

        @Override
        public InputStream getBody() throws IOException {
            return body != null ? body : delegate.getBody();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
