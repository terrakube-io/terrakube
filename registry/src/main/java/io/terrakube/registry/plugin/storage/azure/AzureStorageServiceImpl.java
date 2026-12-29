package io.terrakube.registry.plugin.storage.azure;

import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.UserDelegationKey;
import com.azure.storage.blob.sas.BlobSasPermission;
import com.azure.storage.blob.sas.BlobServiceSasSignatureValues;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.git.GitService;
import io.terrakube.registry.service.git.ModuleVersionDownload;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

@Slf4j
@Builder
public class AzureStorageServiceImpl implements StorageService {

    private static final String CONTAINER_NAME = "registry";
    private static final String BUCKET_DOWNLOAD_MODULE_LOCATION = "%s/terraform/modules/v1/download/%s/%s/%s/%s/module.zip";
    private static final String BLOB_ZIP_MODULE_LOCATION = "%s/%s/%s/%s/module.zip";
    private static final Duration USER_DELEGATION_KEY_LIFETIME = Duration.ofHours(1);
    private static final Duration USER_DELEGATION_KEY_RENEWAL = Duration.ofMinutes(10);

    @NonNull
    BlobServiceClient blobServiceClient;

    @NonNull
    GitService gitService;

    @NonNull
    String registryHostname;

    // Only used when presignedRedirectEnabled is true.
    @Builder.Default
    private int presignedUrlExpirySeconds = 300;

    @Builder.Default
    private boolean presignedRedirectEnabled = false;

    // True when the blobServiceClient authenticates with Microsoft Entra ID instead of the account
    // key. A service SAS needs the account key, so the SAS is signed with a user delegation key.
    @Builder.Default
    private boolean userDelegationSas = false;

    @Builder.Default
    private final AtomicReference<UserDelegationKey> userDelegationKey = new AtomicReference<>();

    @Builder.Default
    private final ReentrantLock userDelegationKeyRenewal = new ReentrantLock();

    @Override
    public String searchModule(String organizationName, String moduleName, String providerName,
            ModuleVersionDownload download) {
        String moduleVersion = download.version();
        String blobName = String.format(BLOB_ZIP_MODULE_LOCATION, organizationName, moduleName, providerName,
                download.archive());

        try {
            BlobContainerClient blobContainerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME);

            log.info("blobContainerClient.exists {}", blobContainerClient.exists());
            if (!blobContainerClient.exists()) {
                blobContainerClient.create();
            }
            log.info("blobName: {}", blobName);
            BlobClient blobClient = blobContainerClient.getBlobClient(blobName);

            if (!blobClient.exists()) {
                gitService.withModuleZip(download, moduleZip -> blobClient.uploadFromFile(moduleZip.getAbsolutePath()));
            }
        } catch (BlobStorageException e) {
            log.error("Azure Blob operation failed for blob {} in container {}: {}", blobName, CONTAINER_NAME,
                    e.getMessage());
            throw new StorageUnavailableException(
                    "Azure Blob operation failed while resolving module path for blob " + blobName, e);
        } catch (IOException e) {
            log.error("IO error while preparing module upload for blob {} in container {}: {}", blobName,
                    CONTAINER_NAME, e.getMessage());
            throw new StorageUnavailableException(
                    "IO error while preparing Azure module upload for blob " + blobName, e);
        }

        return String.format(BUCKET_DOWNLOAD_MODULE_LOCATION, registryHostname, organizationName, moduleName,
                providerName, moduleVersion);
    }

    /**
     * Generates a short-lived, read-only SAS URL for the module ZIP blob so the Terraform client
     * can download it directly from Azure Blob Storage instead of the bytes being proxied through
     * the registry pod.
     *
     * <p>The SAS URL is intentionally not cached alongside the module path (see
     * getModuleVersionPath's 10-minute cache) — its validity window is much shorter than the cache
     * TTL, so every ZIP request gets a fresh SAS token computed here.
     *
     * <p>With a shared-key client (connection string) this is a service SAS. With a Microsoft Entra ID
     * client it is a user delegation SAS, which needs the identity to be allowed
     * {@code Microsoft.Storage/storageAccounts/blobServices/generateUserDelegationKey/action} on the
     * storage account (Storage Blob Delegator), not only a role on the registry container.
     */
    @Override
    public Optional<URI> getPresignedDownloadUrl(String organizationName, String moduleName, String providerName,
            String moduleVersion) {
        return presignObject(String.format(BLOB_ZIP_MODULE_LOCATION, organizationName, moduleName, providerName,
                moduleVersion));
    }

    @Override
    public Optional<URI> presignObject(String blobName) {
        if (!presignedRedirectEnabled) {
            return Optional.empty();
        }

        try {
            BlobContainerClient blobContainerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME);
            BlobClient blobClient = blobContainerClient.getBlobClient(blobName);

            BlobSasPermission permissions = new BlobSasPermission().setReadPermission(true);
            // startTime is set 60 seconds in the past to tolerate clock skew between the registry
            // host and Azure Storage. Without it, a client whose clock is even slightly ahead of
            // the server's can receive AuthenticationFailed ("Signature not valid yet") for an
            // otherwise valid SAS token issued right now.
            OffsetDateTime now = OffsetDateTime.now();
            OffsetDateTime sasExpiry = now.plusSeconds(presignedUrlExpirySeconds);
            BlobServiceSasSignatureValues sasValues = new BlobServiceSasSignatureValues(sasExpiry, permissions)
                    .setStartTime(now.minusMinutes(1));

            String sasToken = userDelegationSas
                    ? blobClient.generateUserDelegationSas(sasValues, userDelegationKey(now, sasExpiry))
                    : blobClient.generateSas(sasValues);
            // Never log the SAS token itself — it carries the signature query string.
            log.info("Generated Azure SAS download URL for container {} blob {}", CONTAINER_NAME, blobName);
            return Optional.of(URI.create(blobClient.getBlobUrl() + "?" + sasToken));
        } catch (Exception e) {
            log.error("Failed to generate Azure SAS URL for blob {} in container {}: {}", blobName, CONTAINER_NAME,
                    e.getMessage());
            throw new StorageUnavailableException("Failed to generate Azure SAS URL for blob " + blobName, e);
        }
    }

    /**
     * Returns a user delegation key that is valid at least until {@code sasExpiry}. The key is
     * requested from Azure Storage once and reused, instead of one extra round trip per module
     * download. It is renewed shortly before it stops covering a new SAS: one request renews it while
     * the others keep signing with the current key, so only a request that finds no usable key waits.
     */
    private UserDelegationKey userDelegationKey(OffsetDateTime now, OffsetDateTime sasExpiry) {
        UserDelegationKey key = userDelegationKey.get();
        if (isValidUntil(key, sasExpiry.plus(USER_DELEGATION_KEY_RENEWAL))) {
            return key;
        }

        if (isValidUntil(key, sasExpiry)) {
            if (!userDelegationKeyRenewal.tryLock()) {
                return key;
            }
            try {
                return renewUserDelegationKey(now, sasExpiry);
            } catch (RuntimeException e) {
                log.warn("Could not renew the Azure Storage user delegation key, still using the one that expires at {}: {}",
                        key.getSignedExpiry(), e.getMessage());
                return key;
            } finally {
                userDelegationKeyRenewal.unlock();
            }
        }

        userDelegationKeyRenewal.lock();
        try {
            return renewUserDelegationKey(now, sasExpiry);
        } finally {
            userDelegationKeyRenewal.unlock();
        }
    }

    // Called with userDelegationKeyRenewal held.
    private UserDelegationKey renewUserDelegationKey(OffsetDateTime now, OffsetDateTime sasExpiry) {
        // Another request may have renewed the key while this one waited for the lock.
        UserDelegationKey key = userDelegationKey.get();
        if (isValidUntil(key, sasExpiry.plus(USER_DELEGATION_KEY_RENEWAL))) {
            return key;
        }
        key = blobServiceClient.getUserDelegationKey(now.minusMinutes(1), sasExpiry.plus(USER_DELEGATION_KEY_LIFETIME));
        userDelegationKey.set(key);
        log.info("Got an Azure Storage user delegation key that expires at {}", key.getSignedExpiry());
        return key;
    }

    private static boolean isValidUntil(UserDelegationKey key, OffsetDateTime time) {
        return key != null && !key.getSignedExpiry().isBefore(time);
    }

    /**
     * Legacy byte-proxy path, retained for the presigned-redirect rollback / compatibility case
     * ({@code presignedRedirectEnabled=false}). An Azure Blob failure here must surface as an
     * error, never as an empty ZIP that Terraform would try to unpack.
     */
    @Override
    public byte[] downloadModule(String organizationName, String moduleName, String providerName,
            String moduleVersion) {
        String blobName = String.format(BLOB_ZIP_MODULE_LOCATION, organizationName, moduleName, providerName,
                moduleVersion);
        try {
            BlobContainerClient containerClient = blobServiceClient.getBlobContainerClient(CONTAINER_NAME);
            log.info("Searching: {}", blobName);
            return containerClient.getBlobClient(blobName).downloadContent().toBytes();
        } catch (BlobStorageException e) {
            log.error("Azure Blob download failed for blob {} in container {}: {}", blobName, CONTAINER_NAME,
                    e.getMessage());
            throw new StorageUnavailableException("Failed to download module ZIP for blob " + blobName, e);
        }
    }

    @Override
    public boolean moduleExists(String organizationName, String moduleName, String providerName, String moduleVersion) {
        return objectExists(String.format(BLOB_ZIP_MODULE_LOCATION, organizationName, moduleName, providerName, moduleVersion));
    }

    @Override
    public Optional<InputStream> readObject(String key) {
        try {
            return Optional.of(blobServiceClient.getBlobContainerClient(CONTAINER_NAME).getBlobClient(key)
                    .openInputStream());
        } catch (BlobStorageException e) {
            if (e.getErrorCode() == BlobErrorCode.BLOB_NOT_FOUND || e.getErrorCode() == BlobErrorCode.CONTAINER_NOT_FOUND) {
                return Optional.empty();
            }
            throw new StorageUnavailableException("Failed to read blob " + key, e);
        }
    }

    @Override
    public boolean objectExists(String key) {
        try {
            BlobContainerClient container = blobServiceClient.getBlobContainerClient(CONTAINER_NAME);
            return container.exists() && container.getBlobClient(key).exists();
        } catch (BlobStorageException e) {
            throw new StorageUnavailableException("Failed to check blob " + key, e);
        }
    }

    @Override
    public void writeObject(String key, Path file, String contentType) {
        try {
            BlobContainerClient container = blobServiceClient.getBlobContainerClient(CONTAINER_NAME);
            container.createIfNotExists();
            BlobClient blobClient = container.getBlobClient(key);
            blobClient.uploadFromFile(file.toString(), true);
            blobClient.setHttpHeaders(new BlobHttpHeaders().setContentType(contentType));
        } catch (BlobStorageException | UncheckedIOException e) {
            throw new StorageUnavailableException("Failed to write blob " + key, e);
        }
    }
}
