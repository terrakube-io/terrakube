package io.terrakube.api.plugin.storage.configuration;

import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.google.cloud.storage.Storage;
import io.terrakube.api.plugin.storage.StorageRetryMetrics;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.aws.AwsStorageTypeProperties;
import io.terrakube.api.plugin.storage.aws.AwsStorageTypeServiceImpl;
import io.terrakube.api.plugin.storage.azure.AzureStorageTypeProperties;
import io.terrakube.api.plugin.storage.azure.AzureStorageTypeServiceImpl;
import io.terrakube.api.plugin.storage.gcp.GcpStorageClients;
import io.terrakube.api.plugin.storage.gcp.GcpStorageTypeProperties;
import io.terrakube.api.plugin.storage.gcp.GcpStorageTypeServiceImpl;
import io.terrakube.api.plugin.storage.local.LocalStorageTypeServiceImpl;
import io.terrakube.api.plugin.streaming.StreamingService;
import lombok.extern.slf4j.Slf4j;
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
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.time.Duration;
import java.util.function.Supplier;

@Configuration
@EnableConfigurationProperties({
        AwsStorageTypeProperties.class,
        AzureStorageTypeProperties.class,
        StorageTypeProperties.class,
        GcpStorageTypeProperties.class
})
@ConditionalOnMissingBean(StorageTypeService.class)
@Slf4j
public class StorageTypeAutoConfiguration {

    static ClientOverrideConfiguration storageClientOverride(AwsStorageTypeProperties props) {
        return ClientOverrideConfiguration.builder()
                .apiCallTimeout(Duration.ofSeconds(props.getApiCallTimeoutSeconds()))
                .apiCallAttemptTimeout(Duration.ofSeconds(props.getApiCallAttemptTimeoutSeconds()))
                .retryPolicy(RetryPolicy.builder(RetryMode.STANDARD)
                        .numRetries(props.getMaxRetryAttempts())
                        .build())
                .build();
    }

    static S3Configuration s3ServiceConfiguration(AwsStorageTypeProperties props) {
        // Checksum behavior is configured on the client below; setting it here as well makes the
        // SDK throw "Checksum behavior has been configured on both S3Configuration and the client".
        return S3Configuration.builder()
                .pathStyleAccessEnabled(props.isPathStyleAccessEnabled())
                .chunkedEncodingEnabled(props.isChunkedEncodingEnabled())
                .build();
    }

    static AwsCredentialsProvider awsCredentialsProvider(
            AwsStorageTypeProperties props, Supplier<AwsCredentialsProvider> defaultProvider) {
        if (props.isEnableRoleAuthentication()) {
            log.info("Creating AWS S3 client with default credential chain (role authentication enabled)");
            return defaultProvider.get();
        }
        boolean hasAccess = props.getAccessKey() != null && !props.getAccessKey().isBlank();
        boolean hasSecret = props.getSecretKey() != null && !props.getSecretKey().isBlank();
        if (!hasAccess && !hasSecret) {
            log.info("No static AWS keys configured; using default credential chain (IRSA / EKS Pod Identity)");
            return defaultProvider.get();
        }
        if (hasAccess != hasSecret) {
            throw new IllegalStateException("Both AwsStorageAccessKey and AwsStorageSecretKey must be set, or leave both empty for IRSA / Pod Identity");
        }
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(props.getAccessKey(), props.getSecretKey()));
    }

    static Region awsRegion(String configuredRegion, Supplier<Region> defaultRegion) {
        if (configuredRegion != null && !configuredRegion.isBlank()) {
            return Region.of(configuredRegion.trim());
        }
        try {
            Region resolved = defaultRegion.get();
            if (resolved != null) {
                return resolved;
            }
        } catch (SdkClientException e) {
            throw new IllegalStateException("AwsStorageRegion is not set and AWS_REGION could not be resolved", e);
        }
        throw new IllegalStateException("AwsStorageRegion is not set and AWS_REGION could not be resolved");
    }

    static S3Client s3CompatibleClient(AwsStorageTypeProperties props, ClientOverrideConfiguration override) {
        Supplier<Region> regionFallback = () -> DefaultAwsRegionProviderChain.builder().build().getRegion();
        String signingRegion = props.getEndpointRegion() != null && !props.getEndpointRegion().isBlank()
                ? props.getEndpointRegion()
                : props.getRegion();
        return S3Client.builder()
                .region(awsRegion(signingRegion, regionFallback))
                .credentialsProvider(awsCredentialsProvider(props, () -> DefaultCredentialsProvider.builder().build()))
                .endpointOverride(URI.create(props.getEndpoint().trim()))
                .serviceConfiguration(s3ServiceConfiguration(props))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(props.isChecksumValidationEnabled()
                        ? ResponseChecksumValidation.WHEN_SUPPORTED
                        : ResponseChecksumValidation.WHEN_REQUIRED)
                .overrideConfiguration(override)
                .build();
    }

    @Bean
    public StorageTypeService terraformOutput(StreamingService streamingService, StorageTypeProperties storageTypeProperties, AzureStorageTypeProperties azureStorageTypeProperties, AwsStorageTypeProperties awsStorageTypeProperties, GcpStorageTypeProperties gcpStorageTypeProperties, StorageRetryMetrics storageRetryMetrics) {
        StorageTypeService storageTypeService = null;
        log.info("StorageType={}", storageTypeProperties.getType());
        switch (storageTypeProperties.getType()) {
            case AZURE:
                BlobServiceClient blobServiceClient = new BlobServiceClientBuilder()
                        .connectionString(
                                String.format("DefaultEndpointsProtocol=https;AccountName=%s;AccountKey=%s;EndpointSuffix=core.windows.net",
                                        azureStorageTypeProperties.getAccountName(),
                                        azureStorageTypeProperties.getAccountKey())
                        ).buildClient();

                storageTypeService = AzureStorageTypeServiceImpl.builder()
                        .blobServiceClient(blobServiceClient)
                        .storageRetryMetrics(storageRetryMetrics)
                        .build();
                break;
            case AWS:
                S3Client s3client;
                S3Presigner s3Presigner;
                ClientOverrideConfiguration s3Override = storageClientOverride(awsStorageTypeProperties);
                AwsCredentialsProvider awsCredentials = awsCredentialsProvider(
                        awsStorageTypeProperties, () -> DefaultCredentialsProvider.builder().build());
                if (awsStorageTypeProperties.getEndpoint() != null && !awsStorageTypeProperties.getEndpoint().isBlank()) {
                    log.info("Creating AWS S3 client with custom endpoint {}", awsStorageTypeProperties.getEndpoint().trim());
                    s3client = s3CompatibleClient(awsStorageTypeProperties, s3Override);
                    String signingRegion = awsStorageTypeProperties.getEndpointRegion() != null && !awsStorageTypeProperties.getEndpointRegion().isBlank()
                            ? awsStorageTypeProperties.getEndpointRegion()
                            : awsStorageTypeProperties.getRegion();
                    Region presignerRegion = awsRegion(signingRegion, () -> DefaultAwsRegionProviderChain.builder().build().getRegion());
                    s3Presigner = S3Presigner.builder()
                            .region(presignerRegion)
                            .credentialsProvider(awsCredentials)
                            .endpointOverride(URI.create(awsStorageTypeProperties.getEndpoint().trim()))
                            .serviceConfiguration(s3ServiceConfiguration(awsStorageTypeProperties))
                            .build();
                } else {
                    Region region = awsRegion(
                            awsStorageTypeProperties.getRegion(),
                            () -> DefaultAwsRegionProviderChain.builder().build().getRegion());
                    s3client = S3Client.builder()
                            .region(region)
                            .credentialsProvider(awsCredentials)
                            .overrideConfiguration(s3Override)
                            .build();
                    s3Presigner = S3Presigner.builder()
                            .region(region)
                            .credentialsProvider(awsCredentials)
                            .build();
                }

                storageTypeService = AwsStorageTypeServiceImpl.builder()
                        .s3client(s3client)
                        .s3Presigner(s3Presigner)
                        .bucketName(awsStorageTypeProperties.getBucketName())
                        .storageRetryMetrics(storageRetryMetrics)
                        .build();
                break;
            case GCP:
                Storage gcpStorage = GcpStorageClients.storage(
                        GcpStorageClients.credentials(gcpStorageTypeProperties.getCredentials()),
                        gcpStorageTypeProperties.getProjectId());

                storageTypeService = GcpStorageTypeServiceImpl.builder()
                        .storage(gcpStorage)
                        .bucketName(gcpStorageTypeProperties.getBucketName())
                        .storageRetryMetrics(storageRetryMetrics)
                        .build();
                break;
            default:
                storageTypeService = LocalStorageTypeServiceImpl.builder()
                        .storageRetryMetrics(storageRetryMetrics)
                        .build();
        }
        return storageTypeService;
    }
}
