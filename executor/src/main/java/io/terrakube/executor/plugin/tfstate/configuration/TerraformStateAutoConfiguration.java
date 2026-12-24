package io.terrakube.executor.plugin.tfstate.configuration;

import com.azure.storage.blob.BlobServiceClient;
import com.google.cloud.storage.Storage;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.executor.plugin.tfstate.StorageRetryMetrics;
import io.terrakube.executor.plugin.tfstate.TerraformOutputPathService;
import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.plugin.tfstate.TerraformStateMetadataService;
import io.terrakube.executor.plugin.tfstate.TerraformStatePathService;
import io.terrakube.executor.plugin.tfstate.api.ApiTerraformStateImpl;
import io.terrakube.executor.plugin.tfstate.aws.AwsTerraformStateImpl;
import io.terrakube.executor.plugin.tfstate.aws.AwsTerraformStateProperties;
import io.terrakube.executor.plugin.tfstate.azure.AzureStorageClients;
import io.terrakube.executor.plugin.tfstate.azure.AzureTerraformStateImpl;
import io.terrakube.executor.plugin.tfstate.azure.AzureTerraformStateProperties;
import io.terrakube.executor.plugin.tfstate.gcp.GcpStorageClients;
import io.terrakube.executor.plugin.tfstate.gcp.GcpTerraformStateImpl;
import io.terrakube.executor.plugin.tfstate.gcp.GcpTerraformStateProperties;
import io.terrakube.executor.plugin.tfstate.http.HttpTerraformStateImpl;
import io.terrakube.executor.plugin.tfstate.local.LocalTerraformStateImpl;
import io.terrakube.executor.service.common.ApiBinaryCacheClient;
import io.terrakube.executor.service.workspace.security.ExecutorTokenManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.net.URI;
import java.util.function.Supplier;

@Slf4j
@Configuration
@EnableConfigurationProperties({
        TerraformStateProperties.class,
        AzureTerraformStateProperties.class,
        AwsTerraformStateProperties.class,
        GcpTerraformStateProperties.class
})
@ConditionalOnMissingBean(TerraformState.class)
public class TerraformStateAutoConfiguration {

    private ExecutorTokenManager executorTokenManager;
    private ApiBinaryCacheClient apiBinaryCacheClient;
    private String apiClientUrl = "";
    private boolean bootstrapAuthEnabled = false;

    @Autowired(required = false)
    void setExecutorTokenManager(ExecutorTokenManager executorTokenManager) {
        this.executorTokenManager = executorTokenManager;
    }

    @Autowired(required = false)
    void setApiBinaryCacheClient(ApiBinaryCacheClient apiBinaryCacheClient) {
        this.apiBinaryCacheClient = apiBinaryCacheClient;
    }

    @Value("${io.terrakube.client.url:}")
    void setApiClientUrl(String apiClientUrl) {
        this.apiClientUrl = apiClientUrl != null ? apiClientUrl : "";
    }

    @Value("${io.terrakube.executor.bootstrap-auth.enabled:false}")
    void setBootstrapAuthEnabled(boolean bootstrapAuthEnabled) {
        this.bootstrapAuthEnabled = bootstrapAuthEnabled;
    }

    @Bean
    public TerraformState terraformState(
            TerrakubeClient terrakubeClient,
            TerraformStateProperties terraformStateProperties,
            AzureTerraformStateProperties azureTerraformStateProperties,
            AwsTerraformStateProperties awsTerraformStateProperties,
            GcpTerraformStateProperties gcpTerraformStateProperties,
            TerraformStatePathService terraformStatePathService,
            TerraformOutputPathService terraformOutputPathService,
            TerraformStateMetadataService terraformStateMetadataService,
            StorageRetryMetrics storageRetryMetrics,
            @org.springframework.beans.factory.annotation.Autowired(required = false) io.terrakube.executor.service.workspace.security.WorkspaceSecurity workspaceSecurity) {
        TerraformState terraformState = null;

        if (terraformStateProperties != null)
            switch (terraformStateProperties.getType()) {
                case AzureTerraformStateImpl:
                    BlobServiceClient blobServiceClient = AzureStorageClients.blobServiceClient(
                            azureTerraformStateProperties.getStorageAccountName(),
                            azureTerraformStateProperties.getStorageAccessKey());

                    terraformState = AzureTerraformStateImpl.builder()
                            .resourceGroupName(azureTerraformStateProperties.getResourceGroupName())
                            .storageAccountName(azureTerraformStateProperties.getStorageAccountName())
                            .storageContainerName(azureTerraformStateProperties.getStorageContainerName())
                            .storageAccessKey(azureTerraformStateProperties.getStorageAccessKey())
                            .blobServiceClient(blobServiceClient)
                            .terrakubeClient(terrakubeClient)
                            .terraformOutputPathService(terraformOutputPathService)
                            .terraformStatePathService(terraformStatePathService)
                            .terraformStateMetadataService(terraformStateMetadataService)
                            .storageRetryMetrics(storageRetryMetrics)
                            .build();
                    break;
                case AwsTerraformStateImpl:
                    boolean usesStaticCredentials = usesStaticAwsCredentials(awsTerraformStateProperties);
                    AwsCredentialsProvider credentialsProvider = usesStaticCredentials
                            ? StaticCredentialsProvider.create(AwsBasicCredentials.create(
                                    awsTerraformStateProperties.getAccessKey(),
                                    awsTerraformStateProperties.getSecretKey()))
                            : DefaultCredentialsProvider.builder().build();

                    String endpoint = awsTerraformStateProperties.getEndpoint() != null
                            && !awsTerraformStateProperties.getEndpoint().isBlank()
                            ? awsTerraformStateProperties.getEndpoint().trim()
                            : null;

                    Supplier<Region> regionFallback = () -> DefaultAwsRegionProviderChain.builder().build().getRegion();
                    S3Client s3client;
                    Region backendRegion;
                    if (endpoint != null) {
                        String clientRegionName = awsTerraformStateProperties.getEndpointRegion() != null
                                && !awsTerraformStateProperties.getEndpointRegion().isBlank()
                                ? awsTerraformStateProperties.getEndpointRegion()
                                : awsTerraformStateProperties.getRegion();
                        Region clientRegion = resolveAwsRegion(clientRegionName, regionFallback);
                        log.info("Creating AWS S3 state client with custom endpoint {} and region {}", endpoint, clientRegion);

                        // Checksum behavior must be configured on the client only; setting it on
                        // S3Configuration as well makes the SDK throw at build time (#3528).
                        S3Configuration serviceConfiguration = S3Configuration.builder()
                                .pathStyleAccessEnabled(awsTerraformStateProperties.isPathStyleAccessEnabled())
                                .chunkedEncodingEnabled(awsTerraformStateProperties.isChunkedEncodingEnabled())
                                .build();

                        s3client = S3Client.builder()
                                .credentialsProvider(credentialsProvider)
                                .region(clientRegion)
                                .endpointOverride(URI.create(endpoint))
                                .serviceConfiguration(serviceConfiguration)
                                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                                .responseChecksumValidation(responseChecksumValidation(awsTerraformStateProperties.isChecksumValidationEnabled()))
                                .build();
                        backendRegion = awsTerraformStateProperties.getRegion() != null
                                && !awsTerraformStateProperties.getRegion().isBlank()
                                ? Region.of(awsTerraformStateProperties.getRegion().trim())
                                : clientRegion;
                    } else {
                        backendRegion = resolveAwsRegion(awsTerraformStateProperties.getRegion(), regionFallback);
                        log.info("Creating AWS S3 state client for region {}", backendRegion);
                        s3client = S3Client.builder()
                                .region(backendRegion)
                                .credentialsProvider(credentialsProvider)
                                .build();
                    }

                    terraformState = AwsTerraformStateImpl.builder()
                            .s3client(s3client)
                            .endpoint(endpoint)
                            .bucketName(awsTerraformStateProperties.getBucketName())
                            .accessKey(usesStaticCredentials ? awsTerraformStateProperties.getAccessKey() : null)
                            .secretKey(usesStaticCredentials ? awsTerraformStateProperties.getSecretKey() : null)
                            .region(backendRegion)
                            .includeBackendKeys(usesStaticCredentials && awsTerraformStateProperties.isIncludeBackendKeys())
                            .useLockfile(awsTerraformStateProperties.isUseLockfile())
                            .pathStyleAccessEnabled(awsTerraformStateProperties.isPathStyleAccessEnabled())
                            .terrakubeClient(terrakubeClient)
                            .terraformStatePathService(terraformStatePathService)
                            .terraformOutputPathService(terraformOutputPathService)
                            .terraformStateMetadataService(terraformStateMetadataService)
                            .storageRetryMetrics(storageRetryMetrics)
                            .build();
                    break;
                case GcpTerraformStateImpl:
                    Storage gcpStorage = GcpStorageClients.storage(
                            GcpStorageClients.credentials(gcpTerraformStateProperties.getCredentials()),
                            gcpTerraformStateProperties.getProjectId());

                    terraformState = GcpTerraformStateImpl.builder().storage(gcpStorage)
                            .terraformStatePathService(terraformStatePathService)
                            .terraformOutputPathService(terraformOutputPathService)
                            .bucketName(gcpTerraformStateProperties.getBucketName())
                            .credentials(gcpTerraformStateProperties.getCredentials())
                            .terrakubeClient(terrakubeClient)
                            .terraformStateMetadataService(terraformStateMetadataService)
                            .storageRetryMetrics(storageRetryMetrics)
                            .build();
                    break;
                case HttpTerraformStateImpl:
                    TerraformState localDelegate = LocalTerraformStateImpl.builder()
                            .terrakubeClient(terrakubeClient)
                            .terraformStatePathService(terraformStatePathService)
                            .terraformOutputPathService(terraformOutputPathService)
                            .terraformStateMetadataService(terraformStateMetadataService)
                            .storageRetryMetrics(storageRetryMetrics)
                            .workspaceSecurity(workspaceSecurity)
                            .build();
                    terraformState = HttpTerraformStateImpl.builder()
                            .terraformStatePathService(terraformStatePathService)
                            .workspaceSecurity(workspaceSecurity)
                            .delegate(localDelegate)
                            .tokenTtlMinutes(terraformStateProperties != null ? terraformStateProperties.getHttpTokenTtlMinutes() : 360)
                            .build();
                    break;
                case ApiTerraformStateImpl:
                    TerraformState apiDelegate = ApiTerraformStateImpl.builder()
                            .terrakubeClient(terrakubeClient)
                            .terraformStatePathService(terraformStatePathService)
                            .terraformOutputPathService(terraformOutputPathService)
                            .terraformStateMetadataService(terraformStateMetadataService)
                            .storageRetryMetrics(storageRetryMetrics)
                            .workspaceSecurity(workspaceSecurity)
                            .executorTokenManager(executorTokenManager)
                            .bootstrapAuthEnabled(bootstrapAuthEnabled)
                            .apiBinaryCacheClient(apiBinaryCacheClient)
                            .apiBaseUrl(apiClientUrl != null ? apiClientUrl : "")
                            .build();
                    terraformState = HttpTerraformStateImpl.builder()
                            .terraformStatePathService(terraformStatePathService)
                            .workspaceSecurity(workspaceSecurity)
                            .delegate(apiDelegate)
                            .tokenTtlMinutes(terraformStateProperties != null ? terraformStateProperties.getHttpTokenTtlMinutes() : 360)
                            .build();
                    break;
                default:
                    terraformState = LocalTerraformStateImpl.builder()
                            .terrakubeClient(terrakubeClient)
                            .terraformStatePathService(terraformStatePathService)
                            .terraformOutputPathService(terraformOutputPathService)
                            .terraformStateMetadataService(terraformStateMetadataService)
                            .storageRetryMetrics(storageRetryMetrics)
                            .workspaceSecurity(workspaceSecurity)
                            .build();
            }
        else
            terraformState = LocalTerraformStateImpl.builder()
                    .terrakubeClient(terrakubeClient)
                    .terraformStatePathService(terraformStatePathService)
                    .terraformStateMetadataService(terraformStateMetadataService)
                    .storageRetryMetrics(storageRetryMetrics)
                    .workspaceSecurity(workspaceSecurity)
                    .build();
        if (terraformStateProperties != null && usesHttpBackend(terraformStateProperties, azureTerraformStateProperties)
                && terraformState != null && !(terraformState instanceof HttpTerraformStateImpl)) {
            log.info("Wrapping {} with HttpTerraformStateImpl for HTTP backend override generation",
                    terraformState.getClass().getSimpleName());
            terraformState = HttpTerraformStateImpl.builder()
                    .terraformStatePathService(terraformStatePathService)
                    .workspaceSecurity(workspaceSecurity)
                    .delegate(terraformState)
                    .tokenTtlMinutes(terraformStateProperties.getHttpTokenTtlMinutes())
                    .build();
        }
        return terraformState;
    }

    /**
     * Azure storage without an account key always uses the HTTP backend. An azurerm backend with
     * Microsoft Entra ID would sign in with the ARM_* identity of the run, which workspace variables and
     * Azure dynamic credentials can change. Through the HTTP backend, Terraform reaches the state only with
     * the workspace scoped token, and the API reads and writes it with its own identity.
     */
    static boolean usesHttpBackend(TerraformStateProperties props, AzureTerraformStateProperties azureProps) {
        return props.isHttpBackend()
                || (props.getType() == TerraformStateType.AzureTerraformStateImpl
                && AzureStorageClients.usesEntraId(azureProps.getStorageAccessKey()));
    }

    static boolean usesStaticAwsCredentials(AwsTerraformStateProperties props) {
        if (props.isEnableRoleAuthentication()) {
            return false;
        }
        boolean accessPresent = props.getAccessKey() != null && !props.getAccessKey().isBlank();
        boolean secretPresent = props.getSecretKey() != null && !props.getSecretKey().isBlank();
        if (accessPresent != secretPresent) {
            throw new IllegalStateException("Both AwsTerraformStateAccessKey and AwsTerraformStateSecretKey must be provided, or leave both unset for IRSA / Pod Identity");
        }
        return accessPresent;
    }

    static Region resolveAwsRegion(String configuredRegion, Supplier<Region> fallback) {
        if (configuredRegion != null && !configuredRegion.isBlank()) {
            return Region.of(configuredRegion.trim());
        }
        try {
            Region detected = fallback.get();
            if (detected == null) {
                throw new IllegalStateException("AwsTerraformStateRegion is unset and no region was found via AWS_REGION or metadata");
            }
            return detected;
        } catch (SdkClientException e) {
            throw new IllegalStateException("AwsTerraformStateRegion is unset and no region was found via AWS_REGION or metadata", e);
        }
    }

    static ResponseChecksumValidation responseChecksumValidation(boolean checksumValidationEnabled) {
        return checksumValidationEnabled
                ? ResponseChecksumValidation.WHEN_SUPPORTED
                : ResponseChecksumValidation.WHEN_REQUIRED;
    }
}
