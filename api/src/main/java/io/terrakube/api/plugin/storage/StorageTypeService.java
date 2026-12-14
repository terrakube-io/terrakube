package io.terrakube.api.plugin.storage;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;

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

    byte[] getTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId);

    byte[] getTerraformStateJson(String organizationId, String workspaceId, String stateFileName);

    void uploadTerraformStateJson(String organizationId, String workspaceId, String stateJson, String stateJsonHistoryId);

    byte[] getCurrentTerraformState(String organizationId, String workspaceId);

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

    String saveContext(int jobId, String jobContext);

    String getContext(int jobId);

    void createContentFile(String contentId, InputStream inputStream);

    byte[] getContentFile(String contentId);

    void deleteModuleStorage(String organizationName, String moduleName, String providerName);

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

    // What an executor without storage access sends through the API (ExecutorOutputController,
    // ExecutorStateController, ContextSpoolController). Every object goes where the read methods above, and the
    // executor's own storage implementations, find it, so an executor that writes to storage directly and one
    // that goes through the API are interchangeable.

    /** The name of one output part: {@code 000001.part}, as {@link StepOutputPartsReader} reads it. */
    static String outputPartName(int partNumber) {
        return String.format("%06d.part", partNumber);
    }

    /** The final output of a step, where {@link #getStepOutput} reads it. Replaces an existing one. */
    void uploadStepOutput(String organizationId, String jobId, String stepId, byte[] data);

    /** One part of a step's output while it runs, where {@link #listStepOutputParts} lists it. */
    void uploadStepOutputPart(String organizationId, String jobId, String stepId, int partNumber, byte[] data);

    /** Removes every output part of a step. Nothing to remove is not an error. */
    void deleteStepOutputParts(String organizationId, String jobId, String stepId);

    /** The plan file of a step, where {@link #getTerraformPlan} reads it. */
    void uploadTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId, byte[] data);

    /** The JSON rendering of a step's plan: the plan file's key with {@code .json} appended. */
    void uploadTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId, byte[] data);

    /** What {@link #uploadTerraformPlanJson} stored, empty when there is none. */
    byte[] getTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId);

    /**
     * The raw state of one state version ({@code state/<historyId>.raw.json}), and nothing else: unlike
     * {@link #uploadState} it leaves the current state of the workspace alone.
     */
    void uploadStateHistoryRaw(String organizationId, String workspaceId, String historyId, byte[] data);

    /** The bundle a plan step keeps for its apply step: {@code plan-artifacts/<org>/<ws>/<job>/<step>/plan-artifacts.tar.gz}. */
    void uploadPlanArtifacts(String organizationId, String workspaceId, String jobId, String stepId, byte[] data);

    /** What {@link #uploadPlanArtifacts} stored, empty when there is none. */
    byte[] getPlanArtifacts(String organizationId, String workspaceId, String jobId, String stepId);

    /** A spooled context patch, where {@link #getSpooledContextPatch} reads it. */
    void saveSpooledContextPatch(String organizationId, String jobId, String stepId, String phase, byte[] data);
}
