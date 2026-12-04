package io.terrakube.api.plugin.state;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.*;

class SizeLimitedInputStreamTest {

    @Test
    void readsAStreamAtTheLimit() throws IOException {
        byte[] data = new byte[10];
        try (InputStream in = new SizeLimitedInputStream(new ByteArrayInputStream(data), 10)) {
            assertArrayEquals(data, in.readAllBytes());
        }
    }

    @Test
    void bulkReadPastTheLimitFailsWith413() {
        InputStream in = new SizeLimitedInputStream(new ByteArrayInputStream(new byte[11]), 10);

        ResponseStatusException error = assertThrows(ResponseStatusException.class, in::readAllBytes);

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, error.getStatusCode());
    }

    @Test
    void singleByteReadPastTheLimitFailsWith413() throws IOException {
        InputStream in = new SizeLimitedInputStream(new ByteArrayInputStream(new byte[3]), 2);
        assertEquals(0, in.read());
        assertEquals(0, in.read());

        ResponseStatusException error = assertThrows(ResponseStatusException.class, in::read);

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, error.getStatusCode());
    }

    @Test
    void skippedBytesCountTowardTheLimit() {
        InputStream in = new SizeLimitedInputStream(new ByteArrayInputStream(new byte[11]), 10);

        assertThrows(ResponseStatusException.class, () -> in.skip(11));
    }

    @Test
    void endOfStreamDoesNotCount() throws IOException {
        InputStream in = new SizeLimitedInputStream(new ByteArrayInputStream(new byte[0]), 0);

        assertEquals(-1, in.read());
        assertEquals(-1, in.read(new byte[4], 0, 4));
    }
}
