package io.terrakube.api.plugin.storage;

import io.terrakube.api.plugin.storage.model.PresignedUrl;
import io.terrakube.common.storage.ModuleArchivePath;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

public interface StorageTypeService {

    byte[] getStepOutput(String organizationId, String jobId, String stepId);

    io.terrakube.api.plugin.storage.model.StepOutputStream getStepOutputStream(
            String organizationId, String jobId, String stepId,
            io.terrakube.api.plugin.storage.model.ByteRange range);

    /**
     * The parts of a step's output archived while the step ran (see {@link StepOutputPartsReader}), as listed
     * from storage, in any order. Empty for a backend that has none.
     */
    default List<io.terrakube.api.plugin.storage.model.StepOutputPart> listStepOutputParts(
            String organizationId, String jobId, String stepId) {
        return List.of();
    }

    /** {@code length} bytes of one part starting at {@code offset}. The caller closes the stream. */
    default InputStream openStepOutputPart(String organizationId, String jobId, String stepId,
                                           String partName, long offset, long length) throws java.io.IOException {
        throw new UnsupportedOperationException("This storage backend does not keep output parts");
    }

    default Optional<PresignedUrl> signPlan(String org, String ws, String job, String step, boolean json, Duration ttl) {
        return Optional.empty();
    }

    default Optional<InputStream> openPlan(String org, String ws, String job, String step, boolean json) throws java.io.IOException {
        return Optional.empty();
    }

    static boolean identical(java.nio.file.Path file, java.util.function.Supplier<Optional<InputStream>> existing) {
        try (InputStream prior = existing.get().orElseThrow(); InputStream staged = java.nio.file.Files.newInputStream(file)) {
            byte[] a = new byte[65536], b = new byte[65536];
            int count;
            while ((count = staged.readNBytes(a, 0, a.length)) > 0) {
                if (prior.readNBytes(b, 0, count) != count || !java.util.Arrays.equals(a, 0, count, b, 0, count)) return false;
            }
            return prior.read() == -1;
        } catch (java.io.IOException | StorageUnavailableException | java.util.NoSuchElementException error) {
            return false;
        }
    }

    byte[] getTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId);

    byte[] getTerraformStateJson(String organizationId, String workspaceId, String stateFileName);

    void uploadTerraformStateJson(String organizationId, String workspaceId, String stateJson, String stateJsonHistoryId);

    byte[] getCurrentTerraformState(String organizationId, String workspaceId);

    /** Read at most length bytes from the start of the current state without buffering the rest. */
    byte[] readCurrentStatePrefix(String organizationId, String workspaceId, int length);

    /**
     * Overwrites the current Terraform state file for the specified workspace.
     * This operation unconditionally overwrites any existing state; this is safe
     * because Terrakube strictly serializes jobs per workspace (at most one job
     * executes on a given workspace at any point in time).
     *
     * @param organizationId the organization UUID
     * @param workspaceId    the workspace UUID
     * @param stateData      the serialized state bytes
     */
    default void saveCurrentTerraformState(String organizationId, String workspaceId, byte[] stateData) {
        throw new UnsupportedOperationException("This storage backend does not support saving current state directly");
    }

    default void deleteCurrentTerraformState(String organizationId, String workspaceId) {
        throw new UnsupportedOperationException("This storage backend does not support deleting current state directly");
    }

    void uploadState(String organizationId, String workspaceId, String terraformState, String historyId);

    /**
     * Stores an immutable historical Terraform JSON state snapshot ({@code state/<historyId>.json})
     * from a spooled file without touching live {@code terraform.tfstate}. Throws
     * {@link StateHistoryAlreadyExistsException} if the snapshot already exists.
     */
    default void saveTerraformStateJsonHistory(
            String organizationId, String workspaceId, String historyId, Path file, long contentLength) {
        throw new UnsupportedOperationException("This storage backend does not support streaming state JSON history");
    }

    /**
     * Stores an immutable historical raw Terraform state snapshot ({@code state/<historyId>.raw.json})
     * from a spooled file without overwriting live {@code terraform.tfstate}. Throws
     * {@link StateHistoryAlreadyExistsException} if the snapshot already exists.
     */
    default void saveRawStateHistory(
            String organizationId, String workspaceId, String historyId, Path file, long contentLength) {
        throw new UnsupportedOperationException("This storage backend does not support streaming raw state history");
    }

    String saveContext(int jobId, String jobContext);

    String getContext(int jobId);

    void createContentFile(String contentId, InputStream inputStream);

    byte[] getContentFile(String contentId);

    void deleteModuleStorage(String organizationName, String moduleName, String providerName);

    /**
     * Deletes the version-only module.zip from earlier releases and any archives of the deleted row.
     * Pass null for a tag move to keep the row's commit archives. Missing files are OK.
     */
    void deleteModuleVersionStorage(String organizationName, String moduleName, String providerName, String version,
            String deletedVersionId);

    /** Only an identified, deleted row has a prefix to remove. */
    static String deletedVersionArchives(String version, String deletedVersionId) {
        return deletedVersionId == null ? null : ModuleArchivePath.ofVersion(version, deletedVersionId);
    }

    /** Prefix of every object a hosted provider stores; see {@link #requireRegistryPrefix}. */
    String HOSTED_PROVIDER_PREFIX = "providers/";

    /**
     * Writes one object where the registry service reads it with {@code readObject(key)}: the bucket root for AWS and
     * GCP, the {@code registry} container for Azure, {@code ~/.terraform-spring-boot/local/} for local storage.
     * Replaces an existing object. Fails the caller (with {@link StorageUnavailableException} where the backend can
     * tell) instead of returning as if it had stored the file.
     */
    void writeRegistryObject(String key, Path file, String contentType);

    /** Whether {@link #writeRegistryObject} stored {@code key}. Throws when storage cannot answer. */
    boolean registryObjectExists(String key);

    /** Deletes every registry object under a hosted provider prefix (see {@link #requireRegistryPrefix}). */
    void deleteRegistryObjects(String keyPrefix);

    /**
     * Guards the registry object methods. A key is {@code providers/{org}/{provider}/{version}/{file}}; a prefix is
     * {@code providers/{org}/{provider}/} or {@code providers/{org}/{provider}/{version}/}, ending with a slash. No
     * segment may be empty, {@code .} or {@code ..}. A bad prefix could otherwise delete the modules, another
     * provider's files, or every hosted provider at once.
     */
    static String requireRegistryKey(String key, boolean prefix) {
        if (key == null || !key.startsWith(HOSTED_PROVIDER_PREFIX) || key.contains("\\")
                || prefix != key.endsWith("/")) {
            throw notARegistryKey(key, prefix);
        }
        String[] segments = (prefix ? key.substring(0, key.length() - 1) : key).split("/", -1);
        boolean depthOk = prefix ? segments.length == 3 || segments.length == 4 : segments.length == 5;
        if (!depthOk) {
            throw notARegistryKey(key, prefix);
        }
        for (String segment : segments) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw notARegistryKey(key, prefix);
            }
        }
        return key;
    }

    private static IllegalArgumentException notARegistryKey(String key, boolean prefix) {
        return new IllegalArgumentException("Not a hosted provider " + (prefix ? "prefix" : "key") + ": " + key);
    }

    static String requireRegistryPrefix(String keyPrefix) {
        return requireRegistryKey(keyPrefix, true);
    }

    void deleteWorkspaceOutputData(String organizationId, List<Integer> jobList);

    void deleteWorkspaceStateData(String organizationId, String workspaceId);

    /**
     * Removes what a plan step stored for its apply step (plan-artifacts/), once the job is over.
     * Best effort and safe to repeat; deleting a workspace removes all of its jobs' artifacts too.
     */
    void deleteJobArtifacts(String organizationId, String workspaceId, int jobId);

    boolean migrateToOrganization(String organizationId, String workspaceId, String migrateToOrganizationId);

    void uploadPolicyEvaluation(String storageUri, String policyEvaluationJson);

    String getPolicyEvaluation(String storageUri);

    void deletePolicyEvaluation(String storageUri);

    /**
     * Retrieve a spooled context patch envelope from object storage.
     * Path: context-spool/<organizationId>/<jobId>/<stepId>-<phase>.json.gz
     *
     * @param organizationId the organization ID
     * @param jobId          the job ID
     * @param stepId         the step ID
     * @param phase          the execution phase ("plan" or "apply")
     * @return raw gzipped bytes of the spooled patch, or null if not found
     */
    default byte[] getSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
        return null;
    }

    /**
     * Delete a spooled context patch from object storage after successful recovery.
     *
     * @param organizationId the organization ID
     * @param jobId          the job ID
     * @param stepId         the step ID
     * @param phase          the execution phase ("plan" or "apply")
     */
    default void deleteSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
    }

    /**
     * Probe whether a spooled context patch exists in object storage.
     *
     * @param organizationId the organization ID
     * @param jobId          the job ID
     * @param stepId         the step ID
     * @param phase          the execution phase ("plan" or "apply")
     * @return true if the spool object exists in storage
     */
    default boolean hasSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
        return false;
    }

    static String formatOutputPartName(int partNumber) {
        if (partNumber < 1) {
            throw new IllegalArgumentException("partNumber must be >= 1: " + partNumber);
        }
        return String.format("%06d.part", partNumber);
    }

    default void saveTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId,
                                   InputStream content, long contentLength) {
        throw new UnsupportedOperationException("This storage backend does not support saving plans via API");
    }

    default void saveTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId,
                                       InputStream content, long contentLength) {
        throw new UnsupportedOperationException("This storage backend does not support saving plan JSON via API");
    }

    default byte[] getTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId) {
        throw new UnsupportedOperationException("This storage backend does not support reading plan JSON via API");
    }

    default void saveStepOutput(String organizationId, String jobId, String stepId,
                                InputStream content, long contentLength) {
        throw new UnsupportedOperationException("This storage backend does not support saving step output via API");
    }

    default void saveStepOutputPart(String organizationId, String jobId, String stepId, int partNumber,
                                    InputStream content, long contentLength) {
        throw new UnsupportedOperationException("This storage backend does not support saving step output parts via API");
    }

    default void deleteStepOutputPart(String organizationId, String jobId, String stepId, int partNumber) {
        throw new UnsupportedOperationException("This storage backend does not support deleting step output parts via API");
    }

    default void deleteStepOutputParts(String organizationId, String jobId, String stepId) {
        throw new UnsupportedOperationException("This storage backend does not support deleting step output parts via API");
    }

    default Optional<PresignedUrl> generateArtifactUploadUrl(String organizationId, String workspaceId,
                                                             int jobId, Duration ttl) {
        return Optional.empty();
    }

    default Optional<PresignedUrl> generateArtifactUploadUrl(String organizationId, String workspaceId,
                                                             int jobId, String stepId, Duration ttl) {
        return generateArtifactUploadUrl(organizationId, workspaceId, jobId, ttl);
    }

    default Optional<PresignedUrl> generateArtifactDownloadUrl(String organizationId, String workspaceId,
                                                               int jobId, Duration ttl) {
        return Optional.empty();
    }

    default Optional<PresignedUrl> generateArtifactDownloadUrl(String organizationId, String workspaceId,
                                                               int jobId, String stepId, Duration ttl) {
        return generateArtifactDownloadUrl(organizationId, workspaceId, jobId, ttl);
    }

    default void saveJobArtifactsStream(String organizationId, String workspaceId, int jobId,
                                        InputStream content, long contentLength) {
        throw new UnsupportedOperationException("This storage backend does not support saving artifact streams via API");
    }

    default void saveJobArtifactsStream(String organizationId, String workspaceId, int jobId, String stepId,
                                        InputStream content, long contentLength) {
        saveJobArtifactsStream(organizationId, workspaceId, jobId, content, contentLength);
    }

    default Optional<InputStream> openJobArtifactsStream(String organizationId, String workspaceId, int jobId) {
        return Optional.empty();
    }

    default Optional<InputStream> openJobArtifactsStream(String organizationId, String workspaceId,
                                                           int jobId, String stepId) {
        return openJobArtifactsStream(organizationId, workspaceId, jobId);
    }

    /** Keys relative to tfbinary/, including sidecars. Only used during the initial inventory. */
    default void inventoryBinaries(java.util.function.Consumer<String> accept) {
        throw new UnsupportedOperationException("Storage does not support binary inventory");
    }

    /** Empty only on confirmed absence. Transient errors must propagate. */
    default Optional<String> binaryIdentity(String key) {
        throw new UnsupportedOperationException("Storage does not support metadata checks");
    }

    default InputStream pinnedBinary(String key, String identity) throws java.io.IOException {
        throw new UnsupportedOperationException("Conditional read unavailable");
    }

    default boolean supportsPinnedBinary() { return false; }

    default boolean cachedBinaryExists(String tool, String version, String os, String arch) {
        return false;
    }

    default void saveCachedBinary(String tool, String version, String os, String arch, Path file, String sha256) {
        throw new UnsupportedOperationException("This storage backend does not support saving cached binaries via API");
    }

    default Optional<String> getCachedBinaryChecksum(String tool, String version, String os, String arch) {
        return Optional.empty();
    }

    default Optional<PresignedUrl> generateBinaryDownloadUrl(String tool, String version, String os, String arch, Duration ttl) {
        return Optional.empty();
    }

    default Optional<InputStream> openCachedBinaryStream(String tool, String version, String os, String arch) {
        return Optional.empty();
    }
}
