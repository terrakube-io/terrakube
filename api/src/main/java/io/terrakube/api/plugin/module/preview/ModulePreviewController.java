package io.terrakube.api.plugin.module.preview;

import io.terrakube.api.plugin.module.preview.ModulePreviewTransactions.Published;
import io.terrakube.api.plugin.module.preview.ModulePreviewTransactions.Source;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.common.storage.ModulePreviewObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * Explicit publication command. Version reads and status edits remain on Elide.
 * Do not wrap the Git fetch or storage calls in a database transaction.
 */
@Slf4j
@RestController
@RequestMapping("/module/v1")
@RequiredArgsConstructor
public class ModulePreviewController {

    private final ModulePreviewTransactions transactions;
    private final ModulePreviewCheckout checkout;
    private final StorageTypeService storage;
    private final Semaphore checkouts = new Semaphore(2);

    public record Request(String branch, String commit, String baseVersion, String label) {}
    public record Result(String version, String commit, String sha256, String branch) {}

    @PostMapping("/organization/{orgId}/module/{moduleId}/preview")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Result> publish(@PathVariable UUID orgId, @PathVariable UUID moduleId,
            @RequestBody Request request, Authentication authentication) {
        String version = ModulePreviewTransactions.version(
                request.branch(), request.baseVersion(), request.label(), request.commit());
        // Authorization precedes the Git fetch and is checked again at each publication boundary.
        Source source = transactions.open(authentication, orgId, moduleId);
        if (!checkouts.tryAcquire()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, "5").cacheControl(CacheControl.noStore()).build();
        }
        String digest;
        try {
            digest = store(authentication, source, request, version);
        } finally {
            checkouts.release();
        }
        Published published = transactions.publish(authentication, source, request.branch(),
                version, request.commit(), digest);
        log.info("Module preview {} for module {} at {} (created={})", published.id(), moduleId,
                published.commit(), published.created());
        return ResponseEntity.status(published.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .cacheControl(CacheControl.noStore())
                .body(new Result(published.version(), published.commit(), published.sha256(), request.branch()));
    }

    private String store(Authentication authentication, Source source, Request request, String version) {
        Path work = null;
        try {
            // The checkout may contain a private deploy key. Set permissions on creation.
            work = Files.createTempDirectory("terrakube-preview-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path zip = work.resolve("module.zip");
            String digest = checkout.snapshot(source, request.branch(), request.commit(), work, zip);
            transactions.checkUpload(authentication, source, request.branch(), version, request.commit(), digest);
            String key = ModulePreviewObject.key(source.organizationId(), source.moduleId(), digest);
            storeIfMissing(source, key, zip);
            return digest;
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (IOException | GitAPIException | RuntimeException ex) {
            throw unavailable(source, ex);
        } finally {
            cleanUp(work, source);
        }
    }

    private void storeIfMissing(Source source, String key, Path zip) {
        // Retries reuse the content-addressed object. Concurrent writers can only supply identical
        // bytes. Never delete it on a late conflict as another version may already reference it.
        try {
            if (!storage.registryObjectExists(key)) {
                storage.writeRegistryObject(key, zip, "application/zip");
            }
        } catch (RuntimeException ex) {
            // A backend may itself throw a ResponseStatusException containing upstream details.
            throw unavailable(source, ex);
        }
    }

    private static void cleanUp(Path work, Source source) {
        if (work == null) {
            return;
        }
        try {
            FileUtils.deleteDirectory(work.toFile());
        } catch (IOException _) {
            log.error("Could not clean up temporary preview data for module {}", source.moduleId());
        }
    }

    private static ResponseStatusException unavailable(Source source, Exception ex) {
        log.warn("Preview preparation failed for module {} ({})", source.moduleId(), ex.getClass().getSimpleName());
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The preview could not be prepared.");
    }
}
