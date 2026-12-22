package io.terrakube.api.plugin.storage;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * InputStream wrapper that enforces a hard upper bound on bytes read without buffering in memory.
 */
public class SizeLimitedInputStream extends FilterInputStream {

    private final long maxBytes;
    private long bytesRead;

    public SizeLimitedInputStream(InputStream in, long maxBytes) {
        super(in);
        if (maxBytes < 0) {
            throw new IllegalArgumentException("maxBytes must be non-negative");
        }
        this.maxBytes = maxBytes;
    }

    @Override
    public int read() throws IOException {
        int b = super.read();
        if (b != -1) {
            incrementAndCheck(1);
        }
        return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        int n = super.read(b, off, len);
        if (n > 0) {
            incrementAndCheck(n);
        }
        return n;
    }

    private void incrementAndCheck(int count) {
        bytesRead += count;
        if (bytesRead > maxBytes) {
            throw new PayloadTooLargeException("Upload payload exceeds maximum allowed size of " + maxBytes + " bytes");
        }
    }
}
