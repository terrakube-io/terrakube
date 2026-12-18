package io.terrakube.api.plugin.state;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.Supplier;

/**
 * Fails an upload once more than {@code limit} bytes have been read, so a spooled upload (#3852)
 * cannot fill the disk. By default it throws a 413 for a configuration-version upload; other
 * uploads pass the exception to throw.
 */
public final class SizeLimitedInputStream extends FilterInputStream {
    private final long limit;
    private final Supplier<? extends RuntimeException> onExceeded;
    private long count;

    SizeLimitedInputStream(InputStream in, long limit) {
        this(in, limit, () -> tooLarge(limit));
    }

    public SizeLimitedInputStream(InputStream in, long limit, Supplier<? extends RuntimeException> onExceeded) {
        super(in);
        this.limit = limit;
        this.onExceeded = onExceeded;
    }

    @Override
    public int read() throws IOException {
        int b = super.read();
        if (b != -1) {
            count(1);
        }
        return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        int n = super.read(b, off, len);
        if (n > 0) {
            count(n);
        }
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        long skipped = super.skip(n);
        if (skipped > 0) {
            count(skipped);
        }
        return skipped;
    }

    private void count(long n) {
        count += n;
        if (count > limit) {
            throw onExceeded.get();
        }
    }

    static ResponseStatusException tooLarge(long limit) {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                "Configuration upload exceeds " + limit + " bytes");
    }
}
