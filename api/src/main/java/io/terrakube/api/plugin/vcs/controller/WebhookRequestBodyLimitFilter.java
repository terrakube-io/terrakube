package io.terrakube.api.plugin.vcs.controller;

import io.terrakube.api.plugin.vcs.WebhookProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Enforces a hard byte limit on public webhook bodies before Spring selects a controller or asks
 * Jackson to deserialize the request. Accepted bytes are replayed unchanged so provider signature
 * verification and payload parsing keep their existing semantics.
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class WebhookRequestBodyLimitFilter extends OncePerRequestFilter {

    private static final String V1_PATH_PREFIX = "/webhook/v1/";
    private static final String V2_PATH_PREFIX = "/webhook/v2/";
    private static final String CANONICAL_V1_PATH_PREFIX = "/api/webhook/v1/";
    private static final String CANONICAL_V2_PATH_PREFIX = "/api/webhook/v2/";

    private final WebhookProperties webhookProperties;

    public WebhookRequestBodyLimitFilter(WebhookProperties webhookProperties) {
        this.webhookProperties = webhookProperties;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!HttpMethod.POST.matches(request.getMethod())) {
            return true;
        }
        String path = applicationPath(request);
        return !path.startsWith(V1_PATH_PREFIX)
                && !path.startsWith(V2_PATH_PREFIX)
                && !path.startsWith(CANONICAL_V1_PATH_PREFIX)
                && !path.startsWith(CANONICAL_V2_PATH_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        int maxPayloadBytes = webhookProperties.getMaxPayloadBytes();
        if (request.getContentLengthLong() > maxPayloadBytes) {
            rejectOversized(response, maxPayloadBytes);
            return;
        }

        byte[] body = request.getInputStream().readNBytes(maxPayloadBytes + 1);
        if (body.length > maxPayloadBytes) {
            rejectOversized(response, maxPayloadBytes);
            return;
        }

        filterChain.doFilter(new CachedBodyRequest(request, body), response);
    }

    private static String applicationPath(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            return path.substring(contextPath.length());
        }
        return path;
    }

    private static void rejectOversized(HttpServletResponse response, int maxPayloadBytes) {
        log.warn("Rejected webhook request body larger than {} bytes", maxPayloadBytes);
        response.reset();
        response.setStatus(HttpStatus.PAYLOAD_TOO_LARGE.value());
        response.setContentLength(0);
    }

    private static final class CachedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;
        private ServletInputStream inputStream;
        private BufferedReader reader;

        private CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        @Override
        public ServletInputStream getInputStream() {
            if (inputStream == null) {
                inputStream = new ByteArrayServletInputStream(body);
            }
            return inputStream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (reader == null) {
                String encoding = getCharacterEncoding();
                if (encoding == null) {
                    encoding = StandardCharsets.ISO_8859_1.name();
                }
                reader = new BufferedReader(new InputStreamReader(getInputStream(), encoding));
            }
            return reader;
        }
    }

    private static final class ByteArrayServletInputStream extends ServletInputStream {

        private final ByteArrayInputStream delegate;

        private ByteArrayServletInputStream(byte[] body) {
            delegate = new ByteArrayInputStream(body);
        }

        @Override
        public boolean isFinished() {
            return delegate.available() == 0;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            try {
                if (!isFinished()) {
                    readListener.onDataAvailable();
                }
                if (isFinished()) {
                    readListener.onAllDataRead();
                }
            } catch (IOException e) {
                readListener.onError(e);
            }
        }

        @Override
        public int read() {
            return delegate.read();
        }

        @Override
        public int read(byte[] bytes, int offset, int length) {
            return delegate.read(bytes, offset, length);
        }
    }
}
