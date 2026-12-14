package io.terrakube.api.plugin.storage.azure;

import io.terrakube.api.plugin.storage.StorageUnavailableException;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.core.util.BinaryData;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.models.BlobListDetails;
import com.azure.storage.blob.models.BlobRange;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.ListBlobsOptions;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import io.terrakube.api.plugin.storage.StepOutputPartsReader;
import io.terrakube.api.plugin.storage.StorageRetryMetrics;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.UploadSpool;
import io.terrakube.api.plugin.storage.model.ByteRange;
import io.terrakube.api.plugin.storage.model.StepOutputPart;
import io.terrakube.api.plugin.storage.model.StepOutputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

@Slf4j
@Builder
public class AzureStorageTypeServiceImpl implements StorageTypeService {

    private static final String CONTAINER_NAME_STATE = "tfstate";
    private static final String CONTAINER_NAME_OUTPUT = "tfoutput";
    private static final String CONTAINER_NAME_REGISTRY = "registry";

    private static final String CONTAINER_TERRAFORM_CONTENT = "content";
    private static final String CONTEXT_FILE = "context/%s/context.json";

    private static final String TERRAFORM_TAR_GZ = "content/%s/terraformContent.tar.gz";
    private static final String CONTEXT_SPOOL_LOCATION = "context-spool/%s/%s/%s-%s.json.gz";
    private static final String WRITE_OPERATION = "write";
    private static final String UPLOAD_COMPLETED = "Upload Object {} completed";

    @NonNull
    BlobServiceClient blobServiceClient;

    @NonNull
    StorageRetryMetrics storageRetryMetrics;

    // A 404 (genuinely not found) returns empty, unchanged from before. Any other failure
    // (network, auth, throttling) is retried, then thrown as StorageUnavailableException instead
    // of silently collapsing into the same empty result as a real "not found" (#3671).
    private byte[] downloadBlob(String containerName, String blobName) {
        return storageRetryMetrics.withRetry("azure", "read", () -> {
            BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(containerName);
            BlobClient blobClient = containerClient.getBlobClient(blobName);
            try {
                log.info("Searching: /{}/{}", containerName, blobName);
                return blobClient.downloadContent().toBytes();
            } catch (BlobStorageException e) {
                if (e.getStatusCode() == 404) {
                    return new byte[0];
                }
                throw e;
            }
        });
    }

    // Shared by every write path (state, context, policy evaluation, and the CLI-driven
    // configuration tarball) - a failed write now fails the caller instead of logging and
    // returning as if it succeeded (#3671).
    private void uploadBlob(String containerName, String blobName, byte[] data) {
        storageRetryMetrics.withRetry("azure", WRITE_OPERATION, () -> {
            BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(containerName);
            containerClient.createIfNotExists();
            BlobClient blobClient = containerClient.getBlobClient(blobName);
            blobClient.upload(BinaryData.fromBytes(data), true);
            log.info(UPLOAD_COMPLETED, blobName);
            return null;
        });
    }

    @Override
    public byte[] getStepOutput(String organizationId, String jobId, String stepId) {
        return downloadBlob(CONTAINER_NAME_OUTPUT, String.format("%s/%s/%s.tfoutput", organizationId, jobId, stepId));
    }

    @Override
    public StepOutputStream getStepOutputStream(String organizationId, String jobId, String stepId, ByteRange range) {
        BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME_OUTPUT);
        BlobClient blobClient = containerClient.getBlobClient(
                String.format("%s/%s/%s.tfoutput", organizationId, jobId, stepId));
        try {
            long size = blobClient.getProperties().getBlobSize();
            if (range == null) {
                return StepOutputStream.of(blobClient.openInputStream(), size, size);
            }
            long start = range.isSuffix() ? Math.max(0, size - range.getSuffixLength()) : range.getStart();
            long endInclusive = range.isSuffix() ? size - 1
                    : (range.getEnd() >= 0 ? Math.min(range.getEnd(), size - 1) : size - 1);
            if (start >= size) {
                return StepOutputStream.missing();
            }
            long count = endInclusive - start + 1;
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            blobClient.downloadStreamWithResponse(buffer, new BlobRange(start, count),
                    null, null, false, null, null);
            String contentRange = "bytes " + start + "-" + endInclusive + "/" + size;
            return StepOutputStream.partial(new ByteArrayInputStream(buffer.toByteArray()), count, contentRange, size);
        } catch (BlobStorageException e) {
            if (e.getStatusCode() == 404 || e.getStatusCode() == 416) {
                return StepOutputStream.missing();
            }
            throw e;
        }
    }

    private static String outputPartsPrefix(String organizationId, String jobId, String stepId) {
        return String.format("%s/%s/%s.parts/", organizationId, jobId, stepId);
    }

    @Override
    public List<StepOutputPart> listStepOutputParts(String organizationId, String jobId, String stepId) {
        BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME_OUTPUT);
        String prefix = outputPartsPrefix(organizationId, jobId, stepId);
        List<StepOutputPart> parts = new java.util.ArrayList<>();
        try {
            containerClient.listBlobs(new ListBlobsOptions().setPrefix(prefix), null).forEach(item -> parts.add(
                    new StepOutputPart(item.getName().substring(prefix.length()),
                            item.getProperties() == null || item.getProperties().getContentLength() == null ? 0 : item.getProperties().getContentLength())));
        } catch (BlobStorageException e) {
            if (e.getStatusCode() != 404) {
                throw e;
            }
        }
        return parts;
    }

    @Override
    public InputStream openStepOutputPart(String organizationId, String jobId, String stepId, String partName, long offset, long length) throws IOException {
        StepOutputPartsReader.requirePartName(partName);
        BlobClient blobClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME_OUTPUT)
                .getBlobClient(outputPartsPrefix(organizationId, jobId, stepId) + partName);
        return blobClient.openInputStream(new com.azure.storage.blob.options.BlobInputStreamOptions().setRange(new BlobRange(offset, length)));
    }

    @Override
    public byte[] getTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId) {
        return downloadBlob(CONTAINER_NAME_STATE, String.format("%s/%s/%s/%s/terraformLibrary.tfPlan", organizationId, workspaceId, jobId, stepId));
    }

    @Override
    public byte[] getTerraformStateJson(String organizationId, String workspaceId, String stateFileName) {
        return downloadBlob(CONTAINER_NAME_STATE, String.format("%s/%s/state/%s.json", organizationId, workspaceId, stateFileName));
    }

    @Override
    public void uploadTerraformStateJson(String organizationId, String workspaceId, String stateJson, String stateJsonHistoryId) {
        String stateFileName = String.format("%s/%s/state/%s.json", organizationId, workspaceId, stateJsonHistoryId);
        log.info("New State JSON Az Storage: {}", stateFileName);
        uploadBlob(CONTAINER_NAME_STATE, stateFileName, stateJson.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public byte[] getCurrentTerraformState(String organizationId, String workspaceId) {
        return downloadBlob(CONTAINER_NAME_STATE, String.format("%s/%s/terraform.tfstate", organizationId, workspaceId));
    }

    @Override
    public void saveCurrentTerraformState(String organizationId, String workspaceId, byte[] stateData) {
        String stateFileName = String.format("%s/%s/terraform.tfstate", organizationId, workspaceId);
        log.info("Saving Current State File Az Storage: {}", stateFileName);
        uploadBlob(CONTAINER_NAME_STATE, stateFileName, stateData);
    }

    @Override
    public void deleteCurrentTerraformState(String organizationId, String workspaceId) {
        String stateFileName = String.format("%s/%s/terraform.tfstate", organizationId, workspaceId);
        log.info("Deleting Current State File Az Storage: {}", stateFileName);
        storageRetryMetrics.withRetry("azure", "delete", () -> {
            BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME_STATE);
            BlobClient blobClient = containerClient.getBlobClient(stateFileName);
            blobClient.deleteIfExists();
            return null;
        });
    }

    @Override
    public void uploadState(String organizationId, String workspaceId, String terraformState, String historyId) {
        String stateFileName = String.format("%s/%s/terraform.tfstate", organizationId, workspaceId);
        String rawStateFileName = String.format("%s/%s/state/%s.raw.json", organizationId, workspaceId, historyId);
        log.info("New State File Az Storage: {}", stateFileName);
        log.info("New State Raw File Az Storage: {}", rawStateFileName);
        byte[] data = terraformState.getBytes(StandardCharsets.UTF_8);
        uploadBlob(CONTAINER_NAME_STATE, stateFileName, data);
        uploadBlob(CONTAINER_NAME_STATE, rawStateFileName, data);
    }

    @Override
    public String saveContext(int jobId, String jobContext) {
        String blobName = String.format(CONTEXT_FILE, jobId);
        log.info("Context file: {}", blobName);
        uploadBlob(CONTAINER_NAME_OUTPUT, blobName, jobContext.getBytes(StandardCharsets.UTF_8));
        return jobContext;
    }

    @Override
    public String getContext(int jobId) {
        byte[] bytes = downloadBlob(CONTAINER_NAME_OUTPUT, String.format(CONTEXT_FILE, jobId));
        if (bytes != null && bytes.length > 0) {
            return new String(bytes, StandardCharsets.UTF_8);
        } else {
            return "{}";
        }
    }

    @Override
    public void createContentFile(String contentId, InputStream inputStream) {
        String blobName = String.format(TERRAFORM_TAR_GZ, contentId);
        log.info("Content file: {}", blobName);

        Path spooled = UploadSpool.spool(contentId, inputStream, null);
        try {
            // Same retry/metrics as uploadBlob, but from the file: the request stream can't be re-read.
            storageRetryMetrics.withRetry("azure", WRITE_OPERATION, () -> {
                BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(CONTAINER_TERRAFORM_CONTENT);
                containerClient.createIfNotExists();
                containerClient.getBlobClient(blobName).uploadFromFile(spooled.toString(), true);
                log.info(UPLOAD_COMPLETED, blobName);
                return null;
            });
        } finally {
            UploadSpool.delete(spooled);
        }
    }

    @Override
    public byte[] getContentFile(String contentId) {
        byte[] bytes = downloadBlob(CONTAINER_TERRAFORM_CONTENT, String.format(TERRAFORM_TAR_GZ, contentId));
        if (bytes != null && bytes.length > 0) {
            return bytes;
        } else {
            return "".getBytes(StandardCharsets.UTF_8);
        }
    }

    @Override
    public void deleteModuleStorage(String organizationName, String moduleName, String providerName) {
        String moduleFolderPath = String.format("%s/%s/%s", organizationName, moduleName, providerName);
        deleteFolderFromContainer(CONTAINER_NAME_REGISTRY, moduleFolderPath);
    }

    @Override
    public void writeRegistryObject(String key, Path file, String contentType) {
        String blobName = StorageTypeService.requireRegistryKey(key, false);
        storageRetryMetrics.withRetry("azure", WRITE_OPERATION, () -> {
            BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME_REGISTRY);
            containerClient.createIfNotExists();
            BlobClient blobClient = containerClient.getBlobClient(blobName);
            blobClient.uploadFromFile(file.toString(), true);
            if (contentType != null) {
                blobClient.setHttpHeaders(new BlobHttpHeaders().setContentType(contentType));
            }
            log.info(UPLOAD_COMPLETED, blobName);
            return null;
        });
    }

    @Override
    public boolean registryObjectExists(String key) {
        String blobName = StorageTypeService.requireRegistryKey(key, false);
        try {
            return blobServiceClient.getBlobContainerClient(CONTAINER_NAME_REGISTRY).getBlobClient(blobName).exists();
        } catch (RuntimeException e) {
            throw new StorageUnavailableException("Unable to check " + blobName + " in Azure", e);
        }
    }

    @Override
    public void deleteRegistryObjects(String keyPrefix) {
        BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME_REGISTRY);
        if (!containerClient.exists()) {
            return;
        }
        deleteFolderFromContainer(CONTAINER_NAME_REGISTRY, StorageTypeService.requireRegistryPrefix(keyPrefix));
    }

    @Override
    public void deleteWorkspaceOutputData(String organizationId, List<Integer> jobList) {
        for (Integer jobId : jobList) {
            String workspaceOutputFolder = String.format("%s/%s", organizationId, jobId);
            deleteFolderFromContainer(CONTAINER_NAME_OUTPUT, workspaceOutputFolder);
            String contextSpoolFolder = String.format("context-spool/%s/%s", organizationId, jobId);
            deleteFolderFromContainer(CONTAINER_NAME_OUTPUT, contextSpoolFolder);
        }
    }

    @Override
    public void deleteWorkspaceStateData(String organizationId, String workspaceId) {
        String moduleFolderPath = String.format("%s/%s", organizationId, workspaceId);
        deleteFolderFromContainer(CONTAINER_NAME_STATE, moduleFolderPath);
        // Plan artifacts live in the same container under their own prefix. The trailing slash keeps
        // one workspace's prefix from matching another whose id starts the same way.
        deleteFolderFromContainer(CONTAINER_NAME_STATE, String.format("plan-artifacts/%s/%s/", organizationId, workspaceId));
    }

    @Override
    public void deleteJobArtifacts(String organizationId, String workspaceId, int jobId) {
        deleteFolderFromContainer(CONTAINER_NAME_STATE, String.format("plan-artifacts/%s/%s/%d/", organizationId, workspaceId, jobId));
    }

    @Override
    public boolean migrateToOrganization(String organizationId, String workspaceId, String migrateToOrganizationId) {
        migrateFolder(CONTAINER_NAME_STATE, organizationId, workspaceId, migrateToOrganizationId);
        migrateFolder(CONTAINER_NAME_OUTPUT, organizationId, workspaceId, migrateToOrganizationId);
        return true;
    }

    private void migrateFolder(String containerName, String organizationId, String workspaceId, String migrateToOrganizationId) {
        try {
            // Define source and target prefixes
            String sourcePrefix = String.format("%s/%s", organizationId, workspaceId);
            String targetPrefix = String.format("%s/%s", migrateToOrganizationId, workspaceId);

            log.info("Migrating from {} to {}", sourcePrefix, targetPrefix);

            // Get the container client for state blobs
            BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(containerName);

            // List objects under the source prefixed path
            ListBlobsOptions options = new ListBlobsOptions().setPrefix(sourcePrefix);
            containerClient.listBlobs(options, null).forEach(blobItem -> {
                String sourceBlobName = blobItem.getName();
                String targetBlobName = sourceBlobName.replaceFirst(sourcePrefix, targetPrefix);

                log.info("Copying {} to {}", sourceBlobName, targetBlobName);

                // Download the blob to memory
                byte[] blobContent = containerClient.getBlobClient(sourceBlobName).downloadContent().toBytes();

                // Upload it to the target location
                containerClient.getBlobClient(targetBlobName).upload(BinaryData.fromBytes(blobContent), true);
            });

            log.info("Migration completed successfully from {} to {}", sourcePrefix, targetPrefix);

        } catch (Exception e) {
            log.error("Migration failed: {}", e.getMessage());
        }
    }

    private void deleteFolderFromContainer(String containerName, String folderPath) {
        BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(containerName);
        ListBlobsOptions options = new ListBlobsOptions().setPrefix(folderPath)
                .setDetails(new BlobListDetails().setRetrieveDeletedBlobs(false).setRetrieveSnapshots(false));
        containerClient.listBlobs(options, null).iterator()
                .forEachRemaining(item -> {
                    log.warn("Deleting file: {}", item.getName());
                    containerClient.getBlobClient(item.getName()).delete();
                });
    }

    @Override
    public void uploadPolicyEvaluation(String storageUri, String policyEvaluationJson) {
        log.info("Uploading policy evaluation to Azure blob: {}", storageUri);
        uploadBlob(CONTAINER_NAME_OUTPUT, storageUri, policyEvaluationJson.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String getPolicyEvaluation(String storageUri) {
        byte[] bytes = downloadBlob(CONTAINER_NAME_OUTPUT, storageUri);
        if (bytes != null && bytes.length > 0) {
            return new String(bytes, StandardCharsets.UTF_8);
        } else {
            return "{}";
        }
    }

    @Override
    public void deletePolicyEvaluation(String storageUri) {
        try {
            BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME_OUTPUT);
            if (containerClient.exists()) {
                BlobClient blobClient = containerClient.getBlobClient(storageUri);
                if (blobClient.exists()) {
                    blobClient.delete();
                    log.info("Deleted policy evaluation from Azure blob: {}", storageUri);
                }
            }
        } catch (Exception e) {
            log.warn("Failed to delete policy evaluation {} from Azure: {}", storageUri, e.getMessage());
        }
    }

    @Override
    public byte[] getSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
        String blobName = String.format(CONTEXT_SPOOL_LOCATION, organizationId, jobId, stepId, phase);
        byte[] bytes = downloadBlob(CONTAINER_NAME_OUTPUT, blobName);
        return (bytes != null && bytes.length > 0) ? bytes : null;
    }

    @Override
    public void deleteSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
        String blobName = String.format(CONTEXT_SPOOL_LOCATION, organizationId, jobId, stepId, phase);
        log.info("Deleting spooled context patch from Azure Blob: {}", blobName);
        storageRetryMetrics.withRetry("azure", "delete", () -> {
            try {
                BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME_OUTPUT);
                BlobClient blobClient = containerClient.getBlobClient(blobName);
                blobClient.deleteIfExists();
                log.info("Successfully deleted spooled context patch {}", blobName);
            } catch (Exception e) {
                log.warn("Error deleting spooled context patch from Azure Blob: {}", e.getMessage());
            }
            return null;
        });
    }

    @Override
    public boolean hasSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
        String blobName = String.format(CONTEXT_SPOOL_LOCATION, organizationId, jobId, stepId, phase);
        try {
            BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME_OUTPUT);
            BlobClient blobClient = containerClient.getBlobClient(blobName);
            return Boolean.TRUE.equals(blobClient.exists());
        } catch (Exception e) {
            log.warn("Error probing spooled context patch in Azure Blob: {}", e.getMessage());
            return false;
        }
    }

    // Plan artifacts live in the state container under their own prefix (the executor's ArtifactStorageKeys).
    private static final String ARTIFACTS_LOCATION = "plan-artifacts/%s/%s/%s/%s/plan-artifacts.tar.gz";
    private static final String PLAN_LOCATION = "%s/%s/%s/%s/terraformLibrary.tfPlan";

    @Override
    public void uploadStepOutput(String organizationId, String jobId, String stepId, byte[] data) {
        uploadBlob(CONTAINER_NAME_OUTPUT, String.format("%s/%s/%s.tfoutput", organizationId, jobId, stepId), data);
    }

    @Override
    public void uploadStepOutputPart(String organizationId, String jobId, String stepId, int partNumber, byte[] data) {
        uploadBlob(CONTAINER_NAME_OUTPUT, outputPartsPrefix(organizationId, jobId, stepId) + StorageTypeService.outputPartName(partNumber), data);
    }

    @Override
    public void deleteStepOutputParts(String organizationId, String jobId, String stepId) {
        String prefix = outputPartsPrefix(organizationId, jobId, stepId);
        storageRetryMetrics.withRetry("azure", "delete", () -> {
            BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME_OUTPUT);
            if (containerClient.exists()) {
                containerClient.listBlobs(new ListBlobsOptions().setPrefix(prefix), null)
                        .forEach(item -> containerClient.getBlobClient(item.getName()).deleteIfExists());
            }
            return null;
        });
    }

    @Override
    public void uploadTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId, byte[] data) {
        uploadBlob(CONTAINER_NAME_STATE, String.format(PLAN_LOCATION, organizationId, workspaceId, jobId, stepId), data);
    }

    @Override
    public void uploadTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId, byte[] data) {
        uploadBlob(CONTAINER_NAME_STATE, String.format(PLAN_LOCATION, organizationId, workspaceId, jobId, stepId) + ".json", data);
    }

    @Override
    public byte[] getTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId) {
        return downloadBlob(CONTAINER_NAME_STATE, String.format(PLAN_LOCATION, organizationId, workspaceId, jobId, stepId) + ".json");
    }

    @Override
    public void uploadStateHistoryRaw(String organizationId, String workspaceId, String historyId, byte[] data) {
        uploadBlob(CONTAINER_NAME_STATE, String.format("%s/%s/state/%s.raw.json", organizationId, workspaceId, historyId), data);
    }

    @Override
    public void uploadPlanArtifacts(String organizationId, String workspaceId, String jobId, String stepId, byte[] data) {
        uploadBlob(CONTAINER_NAME_STATE, String.format(ARTIFACTS_LOCATION, organizationId, workspaceId, jobId, stepId), data);
    }

    @Override
    public byte[] getPlanArtifacts(String organizationId, String workspaceId, String jobId, String stepId) {
        return downloadBlob(CONTAINER_NAME_STATE, String.format(ARTIFACTS_LOCATION, organizationId, workspaceId, jobId, stepId));
    }

    @Override
    public void saveSpooledContextPatch(String organizationId, String jobId, String stepId, String phase, byte[] data) {
        uploadBlob(CONTAINER_NAME_OUTPUT, String.format(CONTEXT_SPOOL_LOCATION, organizationId, jobId, stepId, phase), data);
    }
}
