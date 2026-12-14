package io.terrakube.api.plugin.storage.controller;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExecutorPayloadsTest {

    private static final byte[] BODY = "hello".getBytes(StandardCharsets.UTF_8);
    // sha256("hello")
    private static final String SHA = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";

    private static MockHttpServletRequest request(byte[] body, String sha) {
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/x");
        request.setContent(body);
        if (sha != null) {
            request.addHeader(ExecutorPayloads.SHA256_HEADER, sha);
        }
        return request;
    }

    @Test
    void aMatchingBodyIsAcceptedWhateverTheCaseOfTheHeader() throws IOException {
        ExecutorPayloads payloads = new ExecutorPayloads(1024);
        for (String sha : new String[]{SHA, SHA.toUpperCase(Locale.ROOT)}) {
            ExecutorPayloads.Payload payload = payloads.read(request(BODY, sha));
            assertTrue(payload.accepted());
            assertArrayEquals(BODY, payload.body());
        }
    }

    @Test
    void anEmptyBodyIsAcceptedWithItsChecksum() throws IOException {
        ExecutorPayloads.Payload payload = new ExecutorPayloads(1024)
                .read(request(new byte[0], ExecutorPayloads.sha256(new byte[0])));
        assertTrue(payload.accepted());
    }

    @Test
    void aMissingOrMalformedHeaderIsABadRequest() throws IOException {
        ExecutorPayloads payloads = new ExecutorPayloads(1024);
        for (String sha : new String[]{null, "", "abc", SHA + "0", SHA.replace('a', 'g')}) {
            ExecutorPayloads.Payload payload = payloads.read(request(BODY, sha));
            assertFalse(payload.accepted());
            assertEquals(HttpStatus.BAD_REQUEST, payload.refusal().getStatusCode());
            assertEquals(Map.of("error", "missing-integrity-header"), payload.refusal().getBody());
        }
    }

    @Test
    void aMismatchNamesBothChecksums() throws IOException {
        String other = ExecutorPayloads.sha256("other".getBytes());
        ResponseEntity<Object> refusal = new ExecutorPayloads(1024).read(request(BODY, other)).refusal();
        assertEquals(HttpStatus.CONFLICT, refusal.getStatusCode());
        assertEquals(Map.of("error", "sha256-mismatch", "expected", other, "actual", SHA), refusal.getBody());
    }

    @Test
    void aBodyOverTheLimitIsTooLargeWithOrWithoutContentLength() throws IOException {
        ExecutorPayloads payloads = new ExecutorPayloads(4);
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, payloads.read(request(BODY, SHA)).refusal().getStatusCode());

        // A chunked body has no Content-Length: the limit applies while it is read.
        MockHttpServletRequest chunked = new MockHttpServletRequest("PUT", "/x") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        chunked.setContent(BODY);
        chunked.addHeader(ExecutorPayloads.SHA256_HEADER, SHA);
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, payloads.read(chunked).refusal().getStatusCode());

        assertTrue(new ExecutorPayloads(5).read(request(BODY, SHA)).accepted());
    }

    @Test
    void servedObjectsCarryTheirChecksumAndAbsentOnesAreNotFound() {
        ResponseEntity<byte[]> served = ExecutorPayloads.serve(BODY);
        assertEquals(HttpStatus.OK, served.getStatusCode());
        assertEquals(SHA, served.getHeaders().getFirst(ExecutorPayloads.SHA256_HEADER));

        assertEquals(HttpStatus.NOT_FOUND, ExecutorPayloads.serve(new byte[0]).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, ExecutorPayloads.serve(null).getStatusCode());
        assertNull(ExecutorPayloads.serve(null).getBody());
    }
}
