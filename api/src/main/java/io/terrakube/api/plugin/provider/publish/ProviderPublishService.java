package io.terrakube.api.plugin.provider.publish;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.registry.RegistryChangeFeed;
import io.terrakube.api.plugin.state.SizeLimitedInputStream;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.repository.ProviderImplementationRepository;
import io.terrakube.api.repository.ProviderSigningKeyRepository;
import io.terrakube.api.repository.ProviderVersionRepository;
import io.terrakube.api.rs.VersionStatus;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Implementation;
import io.terrakube.api.rs.provider.implementation.Version;
import io.terrakube.api.rs.provider.signingkey.ProviderSigningKey;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Receives the files of a hosted provider release and decides, per file, whether it is accepted.
 *
 * <p>Order: the checksums file creates the version as a draft and is kept from then on (the first one wins, so two
 * pipelines cannot mix files); the signature is verified on arrival against it and the organization's keys and makes
 * the version verified; manifest and packages are then checked against the signed checksums. A platform row is written
 * only after its package is stored, so the registry never offers a platform whose file is missing or unchecked.
 *
 * <p>Storage calls never run inside a database transaction. The checksums file and signature live in the database too,
 * so their stored copies are rewritten from there whenever one is missing; a later identical upload repairs a release
 * whose storage write failed after the database accepted it.
 */
@Slf4j
@Service
public class ProviderPublishService {

    public static final long MAX_SIGNATURE_BYTES = 64L * 1024;
    public static final long MAX_MANIFEST_BYTES = 64L * 1024;
    private static final int RETRY_AFTER_SECONDS = 5;
    private static final int MAX_PROTOCOLS_LENGTH = 64;
    private static final Pattern PROTOCOL = Pattern.compile("\\d+\\.\\d+");

    // Lowercase names are the values of the publish response that the UI and docs use (like JobStatus).
    @SuppressWarnings("java:S115")
    public enum Result {
        stored, verified, published, unchanged
    }

    @SuppressWarnings("java:S115") // publish response values, like Result
    public enum VersionState {
        draft, verified, published
    }

    private enum PlatformWrite {
        UNCHANGED, FIRST, ADDITIONAL
    }

    /** What the publish response reports (docs/ops/registry-provider-publishing.md). */
    public record Outcome(HttpStatus status, Result result, ReleaseFileName file, Long sizeBytes,
                          VersionState versionState, List<String> warnings) {
    }

    private final ProviderVersionRepository versionRepository;
    private final ProviderImplementationRepository implementationRepository;
    private final ProviderSigningKeyRepository signingKeyRepository;
    private final StorageTypeService storageTypeService;
    private final SignatureVerifier signatureVerifier;
    private final PackageInspector packageInspector;
    private final ProviderPublishEventRecorder eventRecorder;
    private final RegistryChangeFeed registryChanges;
    private final ProviderPublishProperties properties;
    private final TransactionTemplate transaction;
    private final Semaphore packageUploads;
    private final ObjectMapper objectMapper;

    public ProviderPublishService(ProviderVersionRepository versionRepository,
                                  ProviderImplementationRepository implementationRepository,
                                  ProviderSigningKeyRepository signingKeyRepository,
                                  StorageTypeService storageTypeService,
                                  SignatureVerifier signatureVerifier,
                                  PackageInspector packageInspector,
                                  ProviderPublishEventRecorder eventRecorder,
                                  RegistryChangeFeed registryChanges,
                                  ProviderPublishProperties properties,
                                  PlatformTransactionManager transactionManager,
                                  ObjectMapper objectMapper) {
        this.versionRepository = versionRepository;
        this.implementationRepository = implementationRepository;
        this.signingKeyRepository = signingKeyRepository;
        this.storageTypeService = storageTypeService;
        this.signatureVerifier = signatureVerifier;
        this.packageInspector = packageInspector;
        this.eventRecorder = eventRecorder;
        this.registryChanges = registryChanges;
        this.properties = properties;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.packageUploads = new Semaphore(Math.max(1, properties.getMaxConcurrentPackageUploads()));
        this.objectMapper = objectMapper;
    }

    /** The largest body accepted for {@code role}, checked against Content-Length before anything is read. */
    public long limitFor(ReleaseFileName.Role role) {
        return switch (role) {
            case CHECKSUMS -> properties.getMaxChecksumsSizeBytes();
            case SIGNATURE -> MAX_SIGNATURE_BYTES;
            case MANIFEST -> MAX_MANIFEST_BYTES;
            case PACKAGE -> properties.getMaxPackageSizeBytes();
        };
    }

    public Outcome publish(Provider provider, String versionNumber, ReleaseFileName file, InputStream body) {
        Outcome outcome = switch (file.role()) {
            case CHECKSUMS -> publishChecksums(provider, versionNumber, file, body);
            case SIGNATURE -> publishSignature(provider, versionNumber, file, body);
            case MANIFEST -> publishManifest(provider, versionNumber, file, body);
            case PACKAGE -> publishPackage(provider, versionNumber, file, body);
        };
        // Storage and the release transaction have both succeeded. A draft or an identical retry
        // changes nothing in the CLI's version list.
        if (outcome.result() == Result.published && outcome.versionState() == VersionState.published
                && provider.getOrganization() != null) {
            registryChanges.provider(provider.getOrganization().getName(), provider.getName());
        }
        return outcome;
    }

    // --- checksums file -------------------------------------------------------------------------------------------

    private Outcome publishChecksums(Provider provider, String versionNumber, ReleaseFileName file, InputStream body) {
        byte[] content = readAll(body, limitFor(file.role()), file.fileName());
        ChecksumsFile checksums = ChecksumsFile.parse(content, file.fileName());

        Optional<Version> existing = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), versionNumber);
        if (existing.isEmpty()) {
            Optional<Version> created = createDraft(provider, versionNumber, checksums.text());
            if (created.isPresent()) {
                return new Outcome(HttpStatus.CREATED, Result.stored, file, (long) content.length, VersionState.draft,
                        List.of());
            }
            existing = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), versionNumber);
        }
        Version version = existing.orElseThrow(() -> storageUnavailable(null, file.fileName()));
        refuseRemoved(version, file);
        if (!checksums.text().equals(version.getShasums())) {
            throw versionExists(versionNumber, file, "checksums file");
        }
        if (version.isVerified()) {
            ensureReleaseMetadataStored(provider, version, file);
        }
        return new Outcome(HttpStatus.OK, Result.unchanged, file, (long) content.length, state(version), List.of());
    }

    /** Inserts the draft in its own transaction; empty when another request created the version first. */
    private Optional<Version> createDraft(Provider provider, String versionNumber, String checksums) {
        try {
            return Optional.ofNullable(transaction.execute(status -> {
                if (versionRepository.findByProviderIdAndVersionNumber(provider.getId(), versionNumber).isPresent()) {
                    return null;
                }
                Version version = new Version();
                version.setProvider(provider);
                version.setVersionNumber(versionNumber);
                version.setProtocols("5.0");
                version.setStatus(VersionStatus.active);
                version.setVerified(false);
                version.setShasums(checksums);
                return versionRepository.saveAndFlush(version);
            }));
        } catch (DataAccessException | TransactionException e) {
            // The unique constraint on (provider, version number) refused a concurrent insert: the other one won.
            log.info("Version {} {} was created concurrently: {}", provider.getName(), versionNumber, e.getMessage());
            return Optional.empty();
        }
    }

    // --- signature ------------------------------------------------------------------------------------------------

    private Outcome publishSignature(Provider provider, String versionNumber, ReleaseFileName file, InputStream body) {
        byte[] signature = readAll(body, limitFor(file.role()), file.fileName());
        String hint = "Upload " + ReleaseFileName.checksumsName(provider.getName(), versionNumber)
                + " before its signature.";
        Version version = existingVersion(provider, versionNumber, file, hint);
        if (version.getShasums() == null) {
            throw checksumsRequired(file, hint);
        }
        String encoded = Base64.getEncoder().encodeToString(signature);
        if (version.isVerified()) {
            return repeatedSignature(provider, version, file, encoded, signature.length);
        }

        List<ProviderSigningKey> keys = signingKeyRepository.findAllByOrganizationId(provider.getOrganization().getId());
        SignatureVerifier.Verified verified = signatureVerifier.verify(
                version.getShasums().getBytes(StandardCharsets.US_ASCII), signature, keys, file.fileName());

        Boolean won = transaction.execute(status -> {
            Version locked = lockForPublish(version, file, hint);
            if (locked.isVerified()) {
                return false;
            }
            locked.setVerified(true);
            locked.setSigningKey(signingKeyRepository.getReferenceById(verified.key().getId()));
            locked.setShasumsSignature(encoded);
            versionRepository.save(locked);
            return true;
        });
        Version current = reload(version, file, hint);
        if (!Boolean.TRUE.equals(won)) {
            return repeatedSignature(provider, current, file, encoded, signature.length);
        }
        ensureReleaseMetadataStored(provider, current, file);
        eventRecorder.recordEvent(provider.getOrganization(), ProviderPublishAction.version_verified, provider.getName(),
                versionNumber, "signed with key " + verified.key().getKeyId());
        List<String> warnings = new ArrayList<>();
        if (verified.expired()) {
            warnings.add("Signing key " + verified.key().getKeyId() + " expired"
                    + (verified.key().getExpiresDate() == null ? "" : " on " + day(verified.key().getExpiresDate()))
                    + ". Register a new key for later releases.");
        }
        return new Outcome(HttpStatus.CREATED, Result.verified, file, (long) signature.length, state(current), warnings);
    }

    private Outcome repeatedSignature(Provider provider, Version version, ReleaseFileName file, String encoded, long size) {
        if (!encoded.equals(version.getShasumsSignature())) {
            throw versionExists(version.getVersionNumber(), file, "signature");
        }
        ensureReleaseMetadataStored(provider, version, file);
        return new Outcome(HttpStatus.OK, Result.unchanged, file, size, state(version), List.of());
    }

    // --- manifest -------------------------------------------------------------------------------------------------

    private Outcome publishManifest(Provider provider, String versionNumber, ReleaseFileName file, InputStream body) {
        byte[] content = readAll(body, limitFor(file.role()), file.fileName());
        Version version = verifiedVersion(provider, versionNumber, file);
        String expected = signedChecksum(version, file);
        String actual = HexFormat.of().formatHex(sha256().digest(content));
        if (!actual.equals(expected)) {
            throw checksumMismatch(file, actual, expected);
        }
        String protocols = parseProtocols(content, file);
        String hint = verifiedHint(provider, versionNumber);
        Boolean changed = transaction.execute(status -> {
            Version locked = lockForPublish(version, file, hint);
            if (protocols.equals(locked.getProtocols())) {
                return false;
            }
            locked.setProtocols(protocols);
            versionRepository.save(locked);
            return true;
        });
        Version current = reload(version, file, hint);
        boolean updated = Boolean.TRUE.equals(changed);
        return new Outcome(updated ? HttpStatus.CREATED : HttpStatus.OK, updated ? Result.published : Result.unchanged,
                file, (long) content.length, state(current), List.of());
    }

    String parseProtocols(byte[] content, ReleaseFileName file) {
        try {
            JsonNode protocols = objectMapper.readTree(content).path("metadata").path("protocol_versions");
            List<String> values = new ArrayList<>();
            if (protocols.isArray()) {
                for (JsonNode protocol : protocols) {
                    if (!protocol.isTextual() || !PROTOCOL.matcher(protocol.asText()).matches()) {
                        throw invalidManifest(file);
                    }
                    values.add(protocol.asText());
                }
            }
            String joined = String.join(",", values);
            if (values.isEmpty() || joined.length() > MAX_PROTOCOLS_LENGTH) {
                throw invalidManifest(file);
            }
            return joined;
        } catch (IOException _) {
            throw invalidManifest(file);
        }
    }

    // --- platform package -----------------------------------------------------------------------------------------

    private Outcome publishPackage(Provider provider, String versionNumber, ReleaseFileName file, InputStream body) {
        Version version = verifiedVersion(provider, versionNumber, file);
        String expected = signedChecksum(version, file);
        acquireUploadSlot(file);
        Path spooled = null;
        try {
            spooled = PrivateTempFiles.create("provider-package", ".zip");
            String actual = spool(body, limitFor(file.role()), file.fileName(), spooled);
            if (!actual.equals(expected)) {
                throw checksumMismatch(file, actual, expected);
            }
            long size = Files.size(spooled);
            String key = objectKey(provider, version, file.fileName());
            Optional<Implementation> existing =
                    implementationRepository.findByVersionIdAndOsAndArch(version.getId(), file.os(), file.arch());
            if (existing.isPresent() && expected.equalsIgnoreCase(existing.get().getShasum()) && objectExists(key, file)) {
                return new Outcome(HttpStatus.OK, Result.unchanged, file, size, state(version), List.of());
            }
            packageInspector.inspect(spooled, provider.getName(), file.fileName());
            ensureReleaseMetadataStored(provider, version, file);
            writeObject(key, spooled, "application/zip", file);

            UUID repaired = existing.filter(row -> expected.equalsIgnoreCase(row.getShasum()))
                    .map(Implementation::getId).orElse(null);
            PlatformWrite write = recordPlatform(provider, version, file, expected, size, repaired);
            if (write == PlatformWrite.UNCHANGED) {
                return new Outcome(HttpStatus.OK, Result.unchanged, file, size, state(version), List.of());
            }
            eventRecorder.recordEvent(provider.getOrganization(), ProviderPublishAction.platform_published, provider.getName(),
                    versionNumber, file.os() + "_" + file.arch());
            List<String> warnings = write == PlatformWrite.FIRST
                    ? List.of("The new version appears when the registry refreshes its version list (60 seconds by default).")
                    : List.of();
            Version current = reload(version, file, verifiedHint(provider, versionNumber));
            return new Outcome(HttpStatus.CREATED, Result.published, file, size, state(current), warnings);
        } catch (IOException e) {
            throw storageUnavailable(e, file.fileName());
        } finally {
            deleteQuietly(spooled);
            packageUploads.release();
        }
    }

    /**
     * Writes the platform row under the version lock. Unchanged when a concurrent upload of the same package recorded it
     * first ({@code repaired} is the row this upload saw before writing the file, so re-writing a missing file still
     * counts as publishing). When the version was deleted meanwhile, its stored files are deleted once more: the
     * cleanup of the delete may have run before this package was written.
     */
    private PlatformWrite recordPlatform(Provider provider, Version version, ReleaseFileName file, String shasum,
                                         long size, UUID repaired) {
        String hint = verifiedHint(provider, version.getVersionNumber());
        try {
            return transaction.execute(status -> {
                Version locked = lockForPublish(version, file, hint);
                Optional<Implementation> current =
                        implementationRepository.findByVersionIdAndOsAndArch(locked.getId(), file.os(), file.arch());
                if (current.isPresent() && shasum.equalsIgnoreCase(current.get().getShasum())
                        && !current.get().getId().equals(repaired)) {
                    return PlatformWrite.UNCHANGED;
                }
                // Decide under the lock so parallel uploads of different platforms issue just one cache warning.
                boolean first = current.isEmpty() && implementationRepository.countByVersionId(locked.getId()) == 0;
                Implementation platform = current.orElseGet(Implementation::new);
                platform.setVersion(locked);
                platform.setOs(file.os());
                platform.setArch(file.arch());
                platform.setFilename(file.fileName());
                platform.setShasum(shasum);
                platform.setSizeBytes(size);
                implementationRepository.save(platform);
                return first ? PlatformWrite.FIRST : PlatformWrite.ADDITIONAL;
            });
        } catch (ProviderPublishException e) {
            if (!versionRepository.existsById(version.getId())) {
                deleteStoredFiles(provider, version);
            }
            throw e;
        }
    }

    private void deleteStoredFiles(Provider provider, Version version) {
        try {
            storageTypeService.deleteRegistryObjects(versionPrefix(provider, version));
        } catch (RuntimeException e) {
            log.warn("Could not delete the files of deleted version {} {}: {}", provider.getName(),
                    version.getVersionNumber(), e.getMessage());
        }
    }

    /** Bounds the temporary disk package uploads can take: at most N spools per instance, waiting briefly for a slot. */
    private void acquireUploadSlot(ReleaseFileName file) {
        try {
            if (packageUploads.tryAcquire(10, TimeUnit.SECONDS)) {
                return;
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        throw new ProviderPublishException(HttpStatus.SERVICE_UNAVAILABLE, "too_many_uploads",
                "Too many packages are being uploaded at once. Try again shortly.", file.fileName(), 10, null);
    }

    // --- shared ---------------------------------------------------------------------------------------------------

    public static String objectKey(Provider provider, Version version, String fileName) {
        return StorageTypeService.HOSTED_PROVIDER_PREFIX + provider.getOrganization().getId() + "/" + provider.getId()
                + "/" + version.getId() + "/" + fileName;
    }

    public static String versionPrefix(Provider provider, Version version) {
        return StorageTypeService.HOSTED_PROVIDER_PREFIX + provider.getOrganization().getId() + "/" + provider.getId()
                + "/" + version.getId() + "/";
    }

    public static String providerPrefix(Provider provider) {
        return StorageTypeService.HOSTED_PROVIDER_PREFIX + provider.getOrganization().getId() + "/" + provider.getId() + "/";
    }

    /** Writes the checksums file and its signature from the database to storage when either copy is missing. */
    private void ensureReleaseMetadataStored(Provider provider, Version version, ReleaseFileName file) {
        if (!version.isVerified() || version.getShasums() == null || version.getShasumsSignature() == null) {
            return;
        }
        String name = provider.getName();
        String number = version.getVersionNumber();
        writeIfMissing(objectKey(provider, version, ReleaseFileName.checksumsName(name, number)),
                version.getShasums().getBytes(StandardCharsets.US_ASCII), "text/plain", file);
        writeIfMissing(objectKey(provider, version, ReleaseFileName.signatureName(name, number)),
                Base64.getDecoder().decode(version.getShasumsSignature()), "application/octet-stream", file);
    }

    private void writeIfMissing(String key, byte[] content, String contentType, ReleaseFileName file) {
        if (objectExists(key, file)) {
            return;
        }
        Path temporary = null;
        try {
            temporary = PrivateTempFiles.create("provider-release", ".tmp");
            Files.write(temporary, content);
            writeObject(key, temporary, contentType, file);
        } catch (IOException e) {
            throw storageUnavailable(e, file.fileName());
        } finally {
            deleteQuietly(temporary);
        }
    }

    private boolean objectExists(String key, ReleaseFileName file) {
        try {
            return storageTypeService.registryObjectExists(key);
        } catch (RuntimeException e) {
            throw storageUnavailable(e, file.fileName());
        }
    }

    private void writeObject(String key, Path content, String contentType, ReleaseFileName file) {
        try {
            storageTypeService.writeRegistryObject(key, content, contentType);
        } catch (RuntimeException e) {
            throw storageUnavailable(e, file.fileName());
        }
    }

    private Version existingVersion(Provider provider, String versionNumber, ReleaseFileName file, String hint) {
        Version version = versionRepository.findByProviderIdAndVersionNumber(provider.getId(), versionNumber)
                .orElseThrow(() -> checksumsRequired(file, hint));
        refuseRemoved(version, file);
        return version;
    }

    private Version verifiedVersion(Provider provider, String versionNumber, ReleaseFileName file) {
        String hint = verifiedHint(provider, versionNumber);
        Version version = existingVersion(provider, versionNumber, file, hint);
        if (!version.isVerified()) {
            throw checksumsRequired(file, hint);
        }
        return version;
    }

    private static String verifiedHint(Provider provider, String versionNumber) {
        return "Upload " + ReleaseFileName.checksumsName(provider.getName(), versionNumber) + " and "
                + ReleaseFileName.signatureName(provider.getName(), versionNumber) + " first.";
    }

    /**
     * Locks the version and checks it again: it was read before the upload, and a concurrent request may have removed
     * or deleted it since. A deleted version is answered as a request arriving now would be ({@code checksums_required}).
     */
    private Version lockForPublish(Version version, ReleaseFileName file, String hint) {
        Version locked = versionRepository.lockById(version.getId()).orElseThrow(() -> checksumsRequired(file, hint));
        refuseRemoved(locked, file);
        return locked;
    }

    /** The version as committed, for the response; deleted right after this request committed, it is answered as gone. */
    private Version reload(Version version, ReleaseFileName file, String hint) {
        return versionRepository.findById(version.getId()).orElseThrow(() -> checksumsRequired(file, hint));
    }

    private String signedChecksum(Version version, ReleaseFileName file) {
        ChecksumsFile checksums = ChecksumsFile.parse(version.getShasums().getBytes(StandardCharsets.US_ASCII),
                "SHA256SUMS");
        return checksums.sha256For(file.fileName()).orElseThrow(() -> ProviderPublishException.unprocessable(
                "not_in_checksums", file.fileName() + " is not listed in the checksums file of version "
                        + version.getVersionNumber() + ". Only files listed there can be published.", file.fileName()));
    }

    private VersionState state(Version version) {
        if (!version.isVerified()) {
            return VersionState.draft;
        }
        return implementationRepository.countByVersionId(version.getId()) > 0 ? VersionState.published : VersionState.verified;
    }

    private static void refuseRemoved(Version version, ReleaseFileName file) {
        if (version.getStatus() == VersionStatus.removed) {
            throw ProviderPublishException.conflict("version_removed", "Version " + version.getVersionNumber()
                    + " is removed. Restore it to retry the original files. Publish changes under a new version.",
                    file.fileName());
        }
    }

    private static byte[] readAll(InputStream body, long limit, String fileName) {
        try (InputStream in = limited(body, limit, fileName)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            in.transferTo(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw incomplete(fileName, e);
        }
    }

    /** Hash the bounded stream as it is spooled so that even a retry needs no second read of the package. */
    private static String spool(InputStream body, long limit, String fileName, Path spooled) {
        MessageDigest digest = sha256();
        try (InputStream in = new DigestInputStream(limited(body, limit, fileName), digest);
             OutputStream out = Files.newOutputStream(spooled)) {
            in.transferTo(out);
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException | RuntimeException e) {
            if (e instanceof ProviderPublishException publishException) {
                throw publishException;
            }
            throw incomplete(fileName, e);
        }
    }

    private static InputStream limited(InputStream body, long limit, String fileName) {
        return new SizeLimitedInputStream(body, limit,
                () -> ProviderPublishException.tooLarge("file_too_large", limit, fileName, fileName));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("Could not delete temporary file {}: {}", path, e.getMessage());
        }
    }

    private static String day(java.util.Date date) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(date);
    }

    private static ProviderPublishException checksumsRequired(ReleaseFileName file, String hint) {
        return ProviderPublishException.conflict("checksums_required", file.fileName() + " came too early. " + hint,
                file.fileName());
    }

    private static ProviderPublishException versionExists(String versionNumber, ReleaseFileName file, String what) {
        return ProviderPublishException.conflict("version_exists", "Version " + versionNumber + " already exists with a "
                + "different " + what + ". Retry with the original file or publish changes under a new version.",
                file.fileName());
    }

    private static ProviderPublishException checksumMismatch(ReleaseFileName file, String actual, String expected) {
        return ProviderPublishException.unprocessable("checksum_mismatch", file.fileName() + ": SHA-256 is " + actual
                + ", but the checksums file lists " + expected + ".", file.fileName());
    }

    private static ProviderPublishException invalidManifest(ReleaseFileName file) {
        return ProviderPublishException.unprocessable("invalid_manifest", file.fileName() + " must be "
                + "{\"version\":1,\"metadata\":{\"protocol_versions\":[\"5.0\"]}} with one or more protocol versions.",
                file.fileName());
    }

    private static ProviderPublishException incomplete(String fileName, Exception cause) {
        return new ProviderPublishException(HttpStatus.BAD_REQUEST, "incomplete_upload",
                "The upload of " + fileName + " ended before the whole file arrived. Upload it again.", fileName, null, cause);
    }

    private static ProviderPublishException storageUnavailable(Exception cause, String fileName) {
        return new ProviderPublishException(HttpStatus.SERVICE_UNAVAILABLE, "storage_unavailable",
                "File storage is not available. Nothing was published; try again shortly.", fileName,
                RETRY_AFTER_SECONDS, cause);
    }
}
