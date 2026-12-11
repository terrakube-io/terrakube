package io.terrakube.api.plugin.provider.publish;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/**
 * A refused publish request. {@code code} is the stable machine-readable reason listed in docs/ops/registry-provider-publishing.md,
 * {@code detail} says in the publisher's terms what was refused and why, {@code file} names the file when there is one.
 */
@Getter
public class ProviderPublishException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final String file;
    private final Integer retryAfterSeconds;

    public ProviderPublishException(HttpStatus status, String code, String detail, String file) {
        this(status, code, detail, file, null, null);
    }

    public ProviderPublishException(HttpStatus status, String code, String detail, String file,
                                    Integer retryAfterSeconds, Throwable cause) {
        super(detail, cause);
        this.status = status;
        this.code = code;
        this.file = file;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public static ProviderPublishException badRequest(String code, String detail, String file) {
        return new ProviderPublishException(HttpStatus.BAD_REQUEST, code, detail, file);
    }

    public static ProviderPublishException conflict(String code, String detail, String file) {
        return new ProviderPublishException(HttpStatus.CONFLICT, code, detail, file);
    }

    public static ProviderPublishException unprocessable(String code, String detail, String file) {
        return new ProviderPublishException(HttpStatus.UNPROCESSABLE_CONTENT, code, detail, file);
    }

    public static ProviderPublishException tooLarge(String code, long limit, String what, String file) {
        return new ProviderPublishException(HttpStatus.CONTENT_TOO_LARGE, code,
                what + " is larger than the limit of " + humanBytes(limit) + " (" + limit + " bytes).", file);
    }

    public static String humanBytes(long bytes) {
        if (bytes >= 1024L * 1024 * 1024 && bytes % (1024L * 1024 * 1024) == 0) {
            return bytes / (1024L * 1024 * 1024) + " GiB";
        }
        if (bytes >= 1024L * 1024 && bytes % (1024L * 1024) == 0) {
            return bytes / (1024L * 1024) + " MiB";
        }
        if (bytes >= 1024 && bytes % 1024 == 0) {
            return bytes / 1024 + " KiB";
        }
        return bytes + " bytes";
    }
}
