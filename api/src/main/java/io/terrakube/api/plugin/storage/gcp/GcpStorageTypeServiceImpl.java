package io.terrakube.api.plugin.storage.gcp;

import io.terrakube.api.plugin.storage.StateHistoryAlreadyExistsException;
import io.terrakube.api.plugin.storage.StorageUnavailableException;
import com.google.api.gax.paging.Page;
import com.google.cloud.ReadChannel;
import com.google.cloud.storage.*;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import io.terrakube.api.plugin.storage.StepOutputPartsReader;
import io.terrakube.api.plugin.storage.StorageRetryMetrics;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.UploadSpool;
import io.terrakube.api.plugin.storage.model.ByteRange;
import io.terrakube.api.plugin.storage.model.PresignedUrl;
import io.terrakube.api.plugin.storage.model.StepOutputPart;
import io.terrakube.api.plugin.storage.model.StepOutputStream;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Slf4j
@Builder
public class GcpStorageTypeServiceImpl implements StorageTypeService {

    private static final String TERRAFORM_PLAN_FILE = "terraformLibrary.tfPlan";
    private static final String GCP_LOCATION_OUTPUT = "tfoutput/%s/%s/%s.tfoutput";
    private static final String GCP_STATE_LOCATION = "tfstate/%s/%s/%s/%s/" + TERRAFORM_PLAN_FILE;
    private static final String GCP_STATE_PLAN_JSON_LOCATION = GCP_STATE_LOCATION + ".json";
    private static final String GCP_ARTIFACTS_BUNDLE_KEY = "plan-artifacts/%s/%s/%d/plan-artifacts.tar.gz";
    private static final String GCP_BINARY_CACHE_KEY = "tfbinary/%s/%s/%s_%s/%s";
    private static final String GCP_STATE_JSON = "tfstate/%s/%s/state/%s.json";
    private static final String GCP_HISTORY_RAW_STATE = "tfstate/%s/%s/state/%s.raw.json";
    private static final String GCP_CURRENT_STATE = "tfstate/%s/%s/terraform.tfstate/default.tfstate";
    private static final String CONTEXT_JSON = "tfoutput/context/%s/context.json";

    private static final String TERRAFORM_TAR_GZ = "content/%s/terraformContent.tar.gz";
    private static final String CONTEXT_SPOOL_LOCATION = "context-spool/%s/%s/%s-%s.json.gz";
    private static final String WRITE_OPERATION = "write";
    private static final String UPLOAD_COMPLETED = "Upload Object {} completed";

    @NonNull
    private String bucketName;
    @NonNull
    private Storage storage;
    @NonNull
    private StorageRetryMetrics storageRetryMetrics;

    // storage.get() returning null is the SDK's own not-found signal, unchanged from before. Any
    // thrown exception is a genuine failure (network, auth, throttling) - retried, then thrown as
    // StorageUnavailableException instead of silently collapsing into the same empty result as a
    // real "not found" (#3671).
    private byte[] downloadBlob(String blobKey) {
        return storageRetryMetrics.withRetry("gcp", "read", () -> {
            log.info("Searching: {}", blobKey);
            Blob blob = storage.get(BlobId.of(bucketName, blobKey));
            if (blob == null) {
                return new byte[0];
            }
            return blob.getContent();
        });
    }

    // Shared by every write path (state, context, policy evaluation, and the CLI-driven
    // configuration tarball) - a failed write now fails the caller instead of logging and
    // returning as if it succeeded (#3671).
    private void uploadBlob(String blobKey, byte[] data, String contentType) {
        storageRetryMetrics.withRetry("gcp", WRITE_OPERATION, () -> {
            BlobId blobId = BlobId.of(bucketName, blobKey);
            Blob blob = storage.get(blobId);
            if (blob != null) {
                try (WritableByteChannel channel = blob.writer()) {
                    channel.write(ByteBuffer.wrap(data));
                }
            } else {
                BlobInfo.Builder builder = BlobInfo.newBuilder(blobId);
                if (contentType != null) {
                    builder.setContentType(contentType);
                }
                storage.create(builder.build(), data);
            }
            log.info(UPLOAD_COMPLETED, blobKey);
            return null;
        });
    }

    @Override
    public byte[] getStepOutput(String organizationId, String jobId, String stepId) {
        return downloadBlob(String.format(GCP_LOCATION_OUTPUT, organizationId, jobId, stepId));
    }

    @Override
    public StepOutputStream getStepOutputStream(String organizationId, String jobId, String stepId, ByteRange range) {
        String key = String.format(GCP_LOCATION_OUTPUT, organizationId, jobId, stepId);
        Blob blob = storage.get(BlobId.of(bucketName, key));
        if (blob == null || !blob.exists()) {
            return StepOutputStream.missing();
        }
        long size = blob.getSize();
        if (range == null) {
            return StepOutputStream.of(Channels.newInputStream(blob.reader()), size, size);
        }
        long start = range.isSuffix() ? Math.max(0, size - range.getSuffixLength()) : range.getStart();
        long endInclusive = range.isSuffix() ? size - 1
                : (range.getEnd() >= 0 ? Math.min(range.getEnd(), size - 1) : size - 1);
        if (start >= size) {
            return StepOutputStream.missing();
        }
        ReadChannel reader = blob.reader();
        try {
            reader.seek(start);
        } catch (IOException e) {
            log.error("Failed to seek GCP step output {}: {}", key, e.getMessage());
            return StepOutputStream.missing();
        }
        reader.limit(endInclusive + 1);
        String contentRange = "bytes " + start + "-" + endInclusive + "/" + size;
        return StepOutputStream.partial(Channels.newInputStream(reader), endInclusive - start + 1, contentRange, size);
    }

    private static String outputPartsPrefix(String organizationId, String jobId, String stepId) {
        return String.format("tfoutput/%s/%s/%s.parts/", organizationId, jobId, stepId);
    }

    @Override
    public List<StepOutputPart> listStepOutputParts(String organizationId, String jobId, String stepId) {
        String prefix = outputPartsPrefix(organizationId, jobId, stepId);
        List<StepOutputPart> parts = new java.util.ArrayList<>();
        for (Blob blob : storage.list(bucketName, Storage.BlobListOption.prefix(prefix)).iterateAll()) {
            parts.add(new StepOutputPart(blob.getName().substring(prefix.length()), blob.getSize() == null ? 0 : blob.getSize()));
        }
        return parts;
    }

    @Override
    public InputStream openStepOutputPart(String organizationId, String jobId, String stepId, String partName, long offset, long length) throws IOException {
        StepOutputPartsReader.requirePartName(partName);
        Blob blob = storage.get(BlobId.of(bucketName, outputPartsPrefix(organizationId, jobId, stepId) + partName));
        if (blob == null) {
            throw new IOException("Output part not found: " + partName);
        }
        ReadChannel reader = blob.reader();
        reader.seek(offset);
        reader.limit(offset + length);
        return Channels.newInputStream(reader);
    }


    @Override
    public Optional<InputStream> openPlan(String org, String ws, String job, String step, boolean json) throws java.io.IOException {
        String key = String.format(GCP_STATE_LOCATION, org, ws, job, step) + (json ? ".json" : "");
        return openStreamIfPresent(key);
    }

    @Override
    public Optional<PresignedUrl> signPlan(String org, String ws, String job, String step, boolean json, Duration ttl) {
        String key = String.format(GCP_STATE_LOCATION, org, ws, job, step) + (json ? ".json" : "");
        return signGetUrl(key, ttl);
    }

    @Override
    public byte[] getTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId) {
        return downloadBlob(String.format(GCP_STATE_LOCATION, organizationId, workspaceId, jobId, stepId));
    }

    @Override
    public byte[] getTerraformStateJson(String organizationId, String workspaceId, String stateFileName) {
        return downloadBlob(String.format(GCP_STATE_JSON, organizationId, workspaceId, stateFileName));
    }

    @Override
    public void uploadTerraformStateJson(String organizationId, String workspaceId, String stateJson, String stateJsonHistoryId) {
        String currentStateKey = String.format(GCP_STATE_JSON, organizationId, workspaceId, stateJsonHistoryId);
        log.info("Define new Json State File: {}", currentStateKey);
        uploadBlob(currentStateKey, stateJson.getBytes(StandardCharsets.UTF_8), null);
    }

    @Override
    public byte[] getCurrentTerraformState(String organizationId, String workspaceId) {
        return downloadBlob(String.format(GCP_CURRENT_STATE, organizationId, workspaceId));
    }

    @Override
    public byte[] readCurrentStatePrefix(String organizationId, String workspaceId, int length) {
        if (length <= 0) throw new IllegalArgumentException("State prefix length must be positive");
        String key = String.format(GCP_CURRENT_STATE, organizationId, workspaceId);
        return storageRetryMetrics.withRetry("gcp", "read", () -> {
            Blob blob = storage.get(BlobId.of(bucketName, key));
            if (blob == null) return new byte[0];
            try (ReadChannel reader = blob.reader()) {
                reader.limit(length);
                return Channels.newInputStream(reader).readNBytes(length);
            }
        });
    }

    @Override
    public void saveCurrentTerraformState(String organizationId, String workspaceId, byte[] stateData) {
        String currentStateKey = String.format(GCP_CURRENT_STATE, organizationId, workspaceId);
        log.info("Saving Current State File GCP Storage: {}", currentStateKey);
        uploadBlob(currentStateKey, stateData, "application/json");
    }

    @Override
    public void deleteCurrentTerraformState(String organizationId, String workspaceId) {
        String currentStateKey = String.format(GCP_CURRENT_STATE, organizationId, workspaceId);
        log.info("Deleting Current State File GCP Storage: {}", currentStateKey);
        storageRetryMetrics.withRetry("gcp", "delete", () -> {
            // storage.delete returns false when the blob does not exist; ignoring the return value ensures deletion is idempotent
            storage.delete(BlobId.of(bucketName, currentStateKey));
            return null;
        });
    }

    @Override
    public void uploadState(String organizationId, String workspaceId, String terraformState, String historyId) {
        String currentStateKey = String.format(GCP_CURRENT_STATE, organizationId, workspaceId);
        String rawStateKey = String.format(GCP_HISTORY_RAW_STATE, organizationId, workspaceId, historyId);
        log.info("Define new Current State File: {}", currentStateKey);
        log.info("Define new Current Raw History State File: {}", rawStateKey);
        byte[] data = terraformState.getBytes(StandardCharsets.UTF_8);
        uploadBlob(currentStateKey, data, null);
        uploadBlob(rawStateKey, data, null);
    }

    @Override
    public void saveTerraformStateJsonHistory(
            String organizationId, String workspaceId, String historyId, Path file, long contentLength) {
        String stateJsonKey = String.format(GCP_STATE_JSON, organizationId, workspaceId, historyId);
        log.info("Define new Json State File (write-once): {}", stateJsonKey);
        uploadWriteOnceJsonBlob(stateJsonKey, file);
    }

    @Override
    public void saveRawStateHistory(
            String organizationId, String workspaceId, String historyId, Path file, long contentLength) {
        String rawStateKey = String.format(GCP_HISTORY_RAW_STATE, organizationId, workspaceId, historyId);
        log.info("Define new Raw History State File (write-once): {}", rawStateKey);
        uploadWriteOnceJsonBlob(rawStateKey, file);
    }

    private void uploadWriteOnceJsonBlob(String blobKey, Path file) {
        boolean created = Boolean.TRUE.equals(storageRetryMetrics.withRetry("gcp", WRITE_OPERATION, () -> {
            BlobInfo blobInfo = BlobInfo.newBuilder(BlobId.of(bucketName, blobKey))
                    .setContentType("application/json")
                    .build();
            try {
                storage.createFrom(blobInfo, file, Storage.BlobWriteOption.doesNotExist());
                log.info(UPLOAD_COMPLETED, blobKey);
                return true;
            } catch (StorageException e) {
                if (e.getCode() == 412 || e.getCode() == 409) {
                    return false;
                }
                throw e;
            }
        }));
        if (!created && !StorageTypeService.identical(file, () -> openStreamIfPresent(blobKey))) {
            throw new StateHistoryAlreadyExistsException("State history snapshot already exists: " + blobKey);
        }
    }

    @Override
    public String saveContext(int jobId, String jobContext) {
        String blobKey = String.format(CONTEXT_JSON, jobId);
        log.info("context file: {}", blobKey);
        uploadBlob(blobKey, jobContext.getBytes(StandardCharsets.UTF_8), null);
        return jobContext;
    }

    @Override
    public String getContext(int jobId) {
        byte[] bytes = downloadBlob(String.format(CONTEXT_JSON, jobId));
        if (bytes != null && bytes.length > 0) {
            return new String(bytes, StandardCharsets.UTF_8);
        } else {
            return "{}";
        }
    }

    @Override
    public void createContentFile(String contentId, InputStream inputStream) {
        String blobKey = String.format(TERRAFORM_TAR_GZ, contentId);
        log.info("context file: {}", blobKey);

        Path spooled = UploadSpool.spool(contentId, inputStream, null);
        try {
            // Same retry/metrics as uploadBlob, but from the file: the request stream can't be re-read.
            storageRetryMetrics.withRetry("gcp", WRITE_OPERATION, () -> {
                BlobInfo blobInfo = BlobInfo.newBuilder(BlobId.of(bucketName, blobKey)).setContentType("application/gzip").build();
                storage.createFrom(blobInfo, spooled);
                log.info(UPLOAD_COMPLETED, blobKey);
                return null;
            });
        } finally {
            UploadSpool.delete(spooled);
        }
    }

    @Override
    public byte[] getContentFile(String contentId) {
        byte[] bytes = downloadBlob(String.format(TERRAFORM_TAR_GZ, contentId));
        if (bytes != null && bytes.length > 0) {
            return bytes;
        } else {
            return "".getBytes(StandardCharsets.UTF_8);
        }
    }

    @Override
    public void deleteModuleStorage(String organizationName, String moduleName, String providerName) {
        String modulePath = String.format("registry/%s/%s/%s/", organizationName, moduleName, providerName);
        deleteFolderFromBucket(modulePath);

    }

    @Override
    public void deleteModuleVersionStorage(String organizationName, String moduleName, String providerName, String version,
            String deletedVersionId) {
        String archives = StorageTypeService.deletedVersionArchives(version, deletedVersionId);
        String modulePath = String.format("registry/%s/%s/%s/", organizationName, moduleName, providerName);
        storageRetryMetrics.withRetry("gcp", "delete", () -> {
            if (archives != null) {
                deleteFolderFromBucket(modulePath + archives + "/");
            }
            return storage.delete(BlobId.of(bucketName, modulePath + version + "/module.zip"));
        });
    }

    @Override
    public void writeRegistryObject(String key, Path file, String contentType) {
        String blobKey = StorageTypeService.requireRegistryKey(key, false);
        storageRetryMetrics.withRetry("gcp", WRITE_OPERATION, () -> {
            BlobInfo.Builder blobInfo = BlobInfo.newBuilder(BlobId.of(bucketName, blobKey));
            if (contentType != null) {
                blobInfo.setContentType(contentType);
            }
            storage.createFrom(blobInfo.build(), file);
            log.info(UPLOAD_COMPLETED, blobKey);
            return null;
        });
    }

    @Override
    public boolean registryObjectExists(String key) {
        String blobKey = StorageTypeService.requireRegistryKey(key, false);
        try {
            return storage.get(BlobId.of(bucketName, blobKey)) != null;
        } catch (RuntimeException e) {
            throw new StorageUnavailableException("Unable to check " + blobKey + " in GCS", e);
        }
    }

    @Override
    public void deleteRegistryObjects(String keyPrefix) {
        String prefix = StorageTypeService.requireRegistryPrefix(keyPrefix);
        // Every object under the prefix, at any depth and across pages.
        for (Blob blob : storage.list(bucketName, Storage.BlobListOption.prefix(prefix)).iterateAll()) {
            log.info("Deleting object: {}", blob.getName());
            storage.delete(blob.getBlobId());
        }
    }

    @Override
    public void deleteWorkspaceOutputData(String organizationId, List<Integer> jobList) {
        for (Integer jobId : jobList) {
            String outputPath = String.format("tfoutput/%s/%s/", organizationId, jobId);
            deleteFolderFromBucket(outputPath);
            String contextSpoolFolder = String.format("context-spool/%s/%s/", organizationId, jobId);
            deleteFolderFromBucket(contextSpoolFolder);
        }
    }

    @Override
    public void deleteWorkspaceStateData(String organizationId, String workspaceId) {
        String outputPath = String.format("tfstate/%s/%s/", organizationId, workspaceId);
        deleteFolderFromBucket(outputPath);
        deleteFolderFromBucket(String.format("plan-artifacts/%s/%s/", organizationId, workspaceId));
    }

    @Override
    public void deleteJobArtifacts(String organizationId, String workspaceId, int jobId) {
        deleteFolderFromBucket(String.format("plan-artifacts/%s/%s/%d/", organizationId, workspaceId, jobId));
    }

    @Override
    public boolean migrateToOrganization(String organizationId, String workspaceId, String migrateToOrganizationId) {
        migrateFolder(String.format("tfoutput/%s/%s", organizationId, workspaceId), bucketName, String.format("tfoutput/%s/%s", migrateToOrganizationId, workspaceId));
        migrateFolder(String.format("tfstate/%s/%s", organizationId, workspaceId), bucketName, String.format("tfstate /%s/%s", migrateToOrganizationId, workspaceId));
        return true;
    }

    public void migrateFolder(String sourceFolderPath, String destinationBucketName, String destinationFolderPath) {
        log.info("Moving files from {} to {}/{}", sourceFolderPath, destinationBucketName, destinationFolderPath);

        Page<Blob> blobs = storage.list(
                bucketName,
                Storage.BlobListOption.prefix(sourceFolderPath),
                Storage.BlobListOption.currentDirectory()
        );

        for (Blob blob : blobs.iterateAll()) {
            String sourceFileName = blob.getName();
            String destinationFileName = destinationFolderPath + sourceFileName.substring(sourceFolderPath.length());

            // Copy object from source to destination
            CopyWriter copyWriter = storage.copy(
                    Storage.CopyRequest.newBuilder()
                            .setSource(blob.getBlobId())
                            .setTarget(BlobId.of(destinationBucketName, destinationFileName))
                            .build()
            );
            log.info("Copied file: {} to {}/{}", sourceFileName, destinationBucketName, destinationFileName);
        }

        log.info("Completed moving files from {} to {}/{}", sourceFolderPath, destinationBucketName, destinationFolderPath);
    }


    private void deleteFolderFromBucket(String folderPath) {
        Page<Blob> blobs =
                storage.list(
                        bucketName,
                        Storage.BlobListOption.currentDirectory(),
                        Storage.BlobListOption.prefix(folderPath)
                );

        for (Blob blob : blobs.iterateAll()) {
            if (blob.getName().endsWith("/")) {
                deleteFolderFromBucket(blob.getName());
            } else {
                log.info("Deleting object: {}", blob.getName());
                storage.delete(blob.getBlobId());
            }

        }
    }

    @Override
    public void uploadPolicyEvaluation(String storageUri, String policyEvaluationJson) {
        log.info("Uploading policy evaluation to GCP bucket: {}, key: {}", bucketName, storageUri);
        uploadBlob(storageUri, policyEvaluationJson.getBytes(StandardCharsets.UTF_8), "application/json");
    }

    @Override
    public String getPolicyEvaluation(String storageUri) {
        byte[] bytes = downloadBlob(storageUri);
        if (bytes != null && bytes.length > 0) {
            return new String(bytes, StandardCharsets.UTF_8);
        } else {
            return "{}";
        }
    }

    @Override
    public void deletePolicyEvaluation(String storageUri) {
        try {
            log.info("Deleting policy evaluation from GCP bucket: {}, key: {}", bucketName, storageUri);
            BlobId blobId = BlobId.of(bucketName, storageUri);
            storage.delete(blobId);
        } catch (Exception e) {
            log.warn("Failed to delete policy evaluation {} from GCP: {}", storageUri, e.getMessage());
        }
    }

    @Override
    public byte[] getSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
        String key = String.format(CONTEXT_SPOOL_LOCATION, organizationId, jobId, stepId, phase);
        byte[] bytes = downloadBlob(key);
        return (bytes != null && bytes.length > 0) ? bytes : null;
    }

    @Override
    public void deleteSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
        String key = String.format(CONTEXT_SPOOL_LOCATION, organizationId, jobId, stepId, phase);
        log.info("Deleting spooled context patch from GCP: {}", key);
        storageRetryMetrics.withRetry("gcp", "delete", () -> {
            try {
                BlobId blobId = BlobId.of(bucketName, key);
                storage.delete(blobId);
                log.info("Successfully deleted spooled context patch {}", key);
            } catch (Exception e) {
                log.warn("Error deleting spooled context patch from GCP: {}", e.getMessage());
            }
            return null;
        });
    }

    @Override
    public boolean hasSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
        String key = String.format(CONTEXT_SPOOL_LOCATION, organizationId, jobId, stepId, phase);
        try {
            Blob blob = storage.get(BlobId.of(bucketName, key));
            return blob != null && blob.exists();
        } catch (Exception e) {
            log.warn("Error probing spooled context patch in GCP: {}", e.getMessage());
            return false;
        }
    }

    private void uploadStreamToBucket(String blobKey, String spoolId, InputStream content, String contentType) {
        Path spooled = UploadSpool.spool(spoolId, content, null);
        try {
            storageRetryMetrics.withRetry("gcp", WRITE_OPERATION, () -> {
                BlobInfo.Builder builder = BlobInfo.newBuilder(BlobId.of(bucketName, blobKey));
                if (contentType != null) {
                    builder.setContentType(contentType);
                }
                storage.createFrom(builder.build(), spooled);
                log.info(UPLOAD_COMPLETED, blobKey);
                return null;
            });
        } finally {
            UploadSpool.delete(spooled);
        }
    }

    @Override
    public void saveTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId,
                                  InputStream content, long contentLength) {
        String key = String.format(GCP_STATE_LOCATION, organizationId, workspaceId, jobId, stepId);
        uploadStreamToBucket(key, "plan-" + jobId + "-" + stepId, content, "application/octet-stream");
    }

    @Override
    public void saveTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId,
                                      InputStream content, long contentLength) {
        String key = String.format(GCP_STATE_PLAN_JSON_LOCATION, organizationId, workspaceId, jobId, stepId);
        uploadStreamToBucket(key, "plan-json-" + jobId + "-" + stepId, content, "application/json");
    }

    @Override
    public byte[] getTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId) {
        return downloadBlob(String.format(GCP_STATE_PLAN_JSON_LOCATION, organizationId, workspaceId, jobId, stepId));
    }

    @Override
    public void saveStepOutput(String organizationId, String jobId, String stepId,
                               InputStream content, long contentLength) {
        String key = String.format(GCP_LOCATION_OUTPUT, organizationId, jobId, stepId);
        uploadStreamToBucket(key, "output-" + jobId + "-" + stepId, content, "text/plain");
    }

    @Override
    public void saveStepOutputPart(String organizationId, String jobId, String stepId, int partNumber,
                                   InputStream content, long contentLength) {
        String partName = StorageTypeService.formatOutputPartName(partNumber);
        String key = outputPartsPrefix(organizationId, jobId, stepId) + partName;
        uploadStreamToBucket(key, "output-part-" + jobId + "-" + stepId + "-" + partNumber, content, "text/plain");
    }

    @Override
    public void deleteStepOutputPart(String organizationId, String jobId, String stepId, int partNumber) {
        String partName = StorageTypeService.formatOutputPartName(partNumber);
        String key = outputPartsPrefix(organizationId, jobId, stepId) + partName;
        storageRetryMetrics.withRetry("gcp", "delete", () -> {
            storage.delete(BlobId.of(bucketName, key));
            return null;
        });
    }

    @Override
    public void deleteStepOutputParts(String organizationId, String jobId, String stepId) {
        deleteFolderFromBucket(outputPartsPrefix(organizationId, jobId, stepId));
    }

    private static String artifactBundleKey(String organizationId, String workspaceId, int jobId, String stepId) {
        if (stepId != null && !stepId.isBlank()) {
            return String.format("plan-artifacts/%s/%s/%d/%s/plan-artifacts.tar.gz",
                    organizationId, workspaceId, jobId, stepId.trim());
        }
        return String.format(GCP_ARTIFACTS_BUNDLE_KEY, organizationId, workspaceId, jobId);
    }

    @Override
    public Optional<PresignedUrl> generateArtifactUploadUrl(String organizationId, String workspaceId,
                                                            int jobId, Duration ttl) {
        return generateArtifactUploadUrl(organizationId, workspaceId, jobId, null, ttl);
    }

    @Override
    public Optional<PresignedUrl> generateArtifactUploadUrl(String organizationId, String workspaceId,
                                                            int jobId, String stepId, Duration ttl) {
        String key = artifactBundleKey(organizationId, workspaceId, jobId, stepId);
        try {
            BlobInfo blobInfo = BlobInfo.newBuilder(BlobId.of(bucketName, key))
                    .setContentType("application/gzip")
                    .build();
            URL signed = storage.signUrl(
                    blobInfo,
                    ttl.toSeconds(),
                    TimeUnit.SECONDS,
                    Storage.SignUrlOption.httpMethod(HttpMethod.PUT),
                    Storage.SignUrlOption.withV4Signature(),
                    Storage.SignUrlOption.withContentType());
            return Optional.of(new PresignedUrl(
                    signed.toExternalForm(),
                    "PUT",
                    Map.of("Content-Type", "application/gzip"),
                    Instant.now().plus(ttl)));
        } catch (RuntimeException e) {
            log.warn("Unable to generate GCS V4 signed upload URL, falling back to API streaming: {}", e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public Optional<PresignedUrl> generateArtifactDownloadUrl(String organizationId, String workspaceId,
                                                              int jobId, Duration ttl) {
        return generateArtifactDownloadUrl(organizationId, workspaceId, jobId, null, ttl);
    }

    @Override
    public Optional<PresignedUrl> generateArtifactDownloadUrl(String organizationId, String workspaceId,
                                                              int jobId, String stepId, Duration ttl) {
        String key = artifactBundleKey(organizationId, workspaceId, jobId, stepId);
        if (stepId != null && !stepId.isBlank()) {
            Blob stepBlob = storage.get(BlobId.of(bucketName, key));
            if (stepBlob == null || !stepBlob.exists()) {
                String legacyKey = artifactBundleKey(organizationId, workspaceId, jobId, null);
                Blob legacyBlob = storage.get(BlobId.of(bucketName, legacyKey));
                if (legacyBlob != null && legacyBlob.exists()) {
                    key = legacyKey;
                }
            }
        }
        return signGetUrl(key, ttl);
    }

    private Optional<PresignedUrl> signGetUrl(String key, Duration ttl) {
        try {
            BlobInfo blobInfo = BlobInfo.newBuilder(BlobId.of(bucketName, key)).build();
            URL signed = storage.signUrl(
                    blobInfo,
                    ttl.toSeconds(),
                    TimeUnit.SECONDS,
                    Storage.SignUrlOption.httpMethod(HttpMethod.GET),
                    Storage.SignUrlOption.withV4Signature());
            return Optional.of(new PresignedUrl(
                    signed.toExternalForm(),
                    "GET",
                    Map.of(),
                    Instant.now().plus(ttl)));
        } catch (RuntimeException e) {
            log.warn("Unable to generate GCS V4 signed download URL, falling back to API streaming: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private Optional<InputStream> openStreamIfPresent(String key) {
        return storageRetryMetrics.withRetry("gcp", "read", () -> {
            Blob blob = storage.get(BlobId.of(bucketName, key));
            if (blob == null || !blob.exists()) {
                return Optional.empty();
            }
            return Optional.of(Channels.newInputStream(blob.reader()));
        });
    }

    private static String binaryKey(String tool, String version, String os, String arch) {
        return String.format(GCP_BINARY_CACHE_KEY, tool, version, os, arch, tool);
    }

    private static String binaryChecksumKey(String tool, String version, String os, String arch) {
        return binaryKey(tool, version, os, arch) + ".sha256";
    }

    @Override
    public void saveJobArtifactsStream(String organizationId, String workspaceId, int jobId,
                                       InputStream content, long contentLength) {
        saveJobArtifactsStream(organizationId, workspaceId, jobId, null, content, contentLength);
    }

    @Override
    public void saveJobArtifactsStream(String organizationId, String workspaceId, int jobId, String stepId,
                                       InputStream content, long contentLength) {
        String key = artifactBundleKey(organizationId, workspaceId, jobId, stepId);
        uploadStreamToBucket(key, "artifacts-" + jobId, content, "application/gzip");
    }

    @Override
    public Optional<InputStream> openJobArtifactsStream(String organizationId, String workspaceId, int jobId) {
        return openJobArtifactsStream(organizationId, workspaceId, jobId, null);
    }

    @Override
    public Optional<InputStream> openJobArtifactsStream(String organizationId, String workspaceId,
                                                          int jobId, String stepId) {
        String key = artifactBundleKey(organizationId, workspaceId, jobId, stepId);
        Optional<InputStream> stream = openStreamIfPresent(key);
        if (stream.isEmpty() && stepId != null && !stepId.isBlank()) {
            return openStreamIfPresent(artifactBundleKey(organizationId, workspaceId, jobId, null));
        }
        return stream;
    }

    @Override
    public void inventoryBinaries(java.util.function.Consumer<String> accept) {
        storage.list(bucketName, com.google.cloud.storage.Storage.BlobListOption.prefix("tfbinary/"))
                .iterateAll().forEach(b -> accept.accept(b.getName().substring(9)));
    }

    @Override
    public Optional<String> binaryIdentity(String key) {
        return Optional.ofNullable(storage.get(BlobId.of(bucketName, "tfbinary/" + key)))
                .map(blob -> blob.getGeneration().toString());
    }

    @Override public boolean supportsPinnedBinary() { return true; }

    @Override
    public InputStream pinnedBinary(String key, String identity) {
        return java.nio.channels.Channels.newInputStream(storage.reader(
                BlobId.of(bucketName, "tfbinary/" + key, Long.parseLong(identity))));
    }

    @Override
    public boolean cachedBinaryExists(String tool, String version, String os, String arch) {
        try {
            Blob bin = storage.get(BlobId.of(bucketName, binaryKey(tool, version, os, arch)));
            Blob sum = storage.get(BlobId.of(bucketName, binaryChecksumKey(tool, version, os, arch)));
            return bin != null && bin.exists() && sum != null && sum.exists();
        } catch (RuntimeException e) {
            throw new StorageUnavailableException("Unable to check cached binary in GCS", e);
        }
    }

    @Override
    public void saveCachedBinary(String tool, String version, String os, String arch, Path file, String sha256) {
        String binKey = binaryKey(tool, version, os, arch);
        String sumKey = binaryChecksumKey(tool, version, os, arch);
        storageRetryMetrics.withRetry("gcp", WRITE_OPERATION, () -> {
            BlobInfo blobInfo = BlobInfo.newBuilder(BlobId.of(bucketName, binKey))
                    .setContentType("application/octet-stream")
                    .build();
            storage.createFrom(blobInfo, file);
            log.info(UPLOAD_COMPLETED, binKey);
            return null;
        });
        uploadBlob(sumKey, sha256.getBytes(StandardCharsets.UTF_8), "text/plain");
    }

    @Override
    public Optional<String> getCachedBinaryChecksum(String tool, String version, String os, String arch) {
        byte[] bytes = downloadBlob(binaryChecksumKey(tool, version, os, arch));
        if (bytes == null || bytes.length == 0) {
            return Optional.empty();
        }
        String trimmed = new String(bytes, StandardCharsets.UTF_8).trim();
        return trimmed.isEmpty() ? Optional.empty() : Optional.of(trimmed);
    }

    @Override
    public Optional<PresignedUrl> generateBinaryDownloadUrl(String tool, String version, String os, String arch, Duration ttl) {
        return signGetUrl(binaryKey(tool, version, os, arch), ttl);
    }

    @Override
    public Optional<InputStream> openCachedBinaryStream(String tool, String version, String os, String arch) {
        return openStreamIfPresent(binaryKey(tool, version, os, arch));
    }
}
