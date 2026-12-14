package io.terrakube.api.plugin.storage.controller;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Size limit and integrity of what an executor sends through the API instead of writing it to storage itself.
 * A PUT carries {@value #SHA256_HEADER} (lower case hex SHA-256 of the exact body), checked before anything is
 * stored; a GET answers with the same header so the executor can check what it received.
 */
@Slf4j
@Component
public class ExecutorPayloads {

    public static final String SHA256_HEADER = "X-Content-Sha256";

    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-fA-F]{64}$");

    private long maxSizeBytes; // not final: tests lower it

    public ExecutorPayloads(@Value("${io.terrakube.executor-storage.max-size-bytes:104857600}") long maxSizeBytes) {
        this.maxSizeBytes = maxSizeBytes;
    }

    /** The verified body, or the response that refuses it. */
    public record Payload(byte[] body, ResponseEntity<Object> refusal) {
        public boolean accepted() {
            return refusal == null;
        }
    }

    public Payload read(HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > maxSizeBytes) {
            return refuse(ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build());
        }
        String expected = request.getHeader(SHA256_HEADER);
        if (expected == null || !SHA256_HEX.matcher(expected.trim()).matches()) {
            return refuse(ResponseEntity.badRequest().body(Map.of("error", "missing-integrity-header")));
        }
        expected = expected.trim().toLowerCase(Locale.ROOT);
        byte[] body = readBounded(request.getInputStream());
        if (body == null) {
            return refuse(ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build());
        }
        String actual = sha256(body);
        if (!actual.equals(expected)) {
            log.warn("Executor upload to {} refused: SHA-256 {} does not match {}", request.getRequestURI(), actual, expected);
            return refuse(ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "sha256-mismatch", "expected", expected, "actual", actual)));
        }
        return new Payload(body, null);
    }

    /** 200 with the object and its SHA-256, or 404 when there is none. */
    public static ResponseEntity<byte[]> serve(byte[] data) {
        if (data == null || data.length == 0) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(SHA256_HEADER, sha256(data))
                .body(data);
    }

    public static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    // Null when the body is larger than the limit (a chunked body has no Content-Length to check up front).
    private byte[] readBounded(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxSizeBytes) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static Payload refuse(ResponseEntity<Object> response) {
        return new Payload(null, response);
    }
}
