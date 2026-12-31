package io.terrakube.api.plugin.vcs.controller;

import io.terrakube.api.plugin.vcs.WebhookProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebhookRequestBodyLimitFilterTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "/webhook/v1/00000000-0000-0000-0000-000000000000",
            "/webhook/v2/00000000-0000-0000-0000-000000000000",
            "/api/webhook/v1/00000000-0000-0000-0000-000000000000",
            "/api/webhook/v2/00000000-0000-0000-0000-000000000000"
    })
    void rejectsDeclaredOversizedBodiesBeforeDispatch(String path) throws Exception {
        WebhookRequestBodyLimitFilter filter = filterWithLimit(4);
        MockHttpServletRequest request = request(path, new byte[0], 5);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean dispatchReached = new AtomicBoolean();

        filter.doFilter(request, response, (ignoredRequest, ignoredResponse) -> dispatchReached.set(true));

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE.value(), response.getStatus());
        assertEquals(0, response.getContentAsByteArray().length);
        assertFalse(dispatchReached.get());
    }

    @Test
    void rejectsChunkedOversizedBodyBeforeDispatch() throws Exception {
        WebhookRequestBodyLimitFilter filter = filterWithLimit(4);
        MockHttpServletRequest request = request(
                "/webhook/v2/00000000-0000-0000-0000-000000000000", new byte[] {1, 2, 3, 4, 5}, -1);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean dispatchReached = new AtomicBoolean();

        filter.doFilter(request, response, (ignoredRequest, ignoredResponse) -> dispatchReached.set(true));

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE.value(), response.getStatus());
        assertFalse(dispatchReached.get());
    }

    @Test
    void passesBoundedWebhookBodyUnchanged() throws Exception {
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);
        WebhookRequestBodyLimitFilter filter = filterWithLimit(payload.length);
        MockHttpServletRequest request = request(
                "/webhook/v2/00000000-0000-0000-0000-000000000000", payload, payload.length);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<byte[]> dispatchedBody = new AtomicReference<>();

        filter.doFilter(request, response,
                (filteredRequest, ignoredResponse) -> dispatchedBody.set(filteredRequest.getInputStream().readAllBytes()));

        assertEquals(HttpStatus.OK.value(), response.getStatus());
        assertArrayEquals(payload, dispatchedBody.get());
    }

    @Test
    void leavesNonWebhookRequestsUntouched() throws Exception {
        byte[] payload = new byte[] {1, 2, 3, 4, 5};
        WebhookRequestBodyLimitFilter filter = filterWithLimit(4);
        MockHttpServletRequest request = request("/api/v1/other", payload, payload.length);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean dispatchReached = new AtomicBoolean();

        filter.doFilter(request, response, (filteredRequest, ignoredResponse) -> {
            assertArrayEquals(payload, filteredRequest.getInputStream().readAllBytes());
            dispatchReached.set(true);
        });

        assertTrue(dispatchReached.get());
        assertEquals(HttpStatus.OK.value(), response.getStatus());
    }

    private static WebhookRequestBodyLimitFilter filterWithLimit(int maxPayloadBytes) {
        WebhookProperties properties = new WebhookProperties();
        properties.setMaxPayloadBytes(maxPayloadBytes);
        return new WebhookRequestBodyLimitFilter(properties);
    }

    private static MockHttpServletRequest request(String path, byte[] body, long contentLength) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path) {
            @Override
            public long getContentLengthLong() {
                return contentLength;
            }

            @Override
            public int getContentLength() {
                return contentLength < 0 ? -1 : Math.toIntExact(contentLength);
            }
        };
        request.setContent(body);
        return request;
    }
}
