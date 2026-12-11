package io.terrakube.api.plugin.provider.publish;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Limits for uploaded provider releases and their documentation. Every limit is checked against
 * {@code Content-Length} before the body is read and again while it is read.
 */
@Component
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.provider.publish")
public class ProviderPublishProperties {

    /** Largest platform package (zip archive) accepted, in bytes. */
    private long maxPackageSizeBytes = 500L * 1024 * 1024;

    /** Largest checksums file accepted, in bytes. */
    private long maxChecksumsSizeBytes = 1024L * 1024;

    /** Largest total of page text in one documentation set, uncompressed, in bytes. */
    private long maxDocumentationSizeBytes = 20L * 1024 * 1024;

    /** Largest single documentation page, in bytes. */
    private long maxDocumentationPageSizeBytes = 1024L * 1024;

    /** Most pages (and archive entries) accepted in one documentation set. */
    private int maxDocumentationPages = 2000;

    /** Package uploads one API instance spools at once; each can take up to the package limit of temporary disk. */
    private int maxConcurrentPackageUploads = 4;
}
