package io.terrakube.registry.plugin.storage.configuration;


import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.google.auth.oauth2.GoogleCredentials;
import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.aws.AwsStorageServiceImpl;
import io.terrakube.registry.plugin.storage.aws.AwsStorageServiceProperties;
import io.terrakube.registry.plugin.storage.azure.AzureStorageServiceImpl;
import io.terrakube.registry.plugin.storage.azure.AzureStorageServiceProperties;
import io.terrakube.registry.plugin.storage.gcp.GcpStorageClients;
import io.terrakube.registry.plugin.storage.gcp.GcpStorageServiceImpl;
import io.terrakube.registry.plugin.storage.gcp.GcpStorageServiceProperties;
import io.terrakube.registry.plugin.storage.local.LocalStorageServiceImpl;
import io.terrakube.registry.service.git.GitServiceImpl;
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
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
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
        AzureStorageServiceProperties.class,
        StorageProperties.class,
        OpenRegistryProperties.class,
        AwsStorageServiceProperties.class,
        GcpStorageServiceProperties.class
})
@ConditionalOnMissingBean(StorageService.class)
@Slf4j
public class StorageAutoConfiguration {

    @Bean
    public StorageService terraformOutput(OpenRegistryProperties openRegistryProperties, StorageProperties storageProperties, AzureStorageServiceProperties azureStorageServiceProperties, AwsStorageServiceProperties awsStorageServiceProperties, GcpStorageServiceProperties gcpStorageServiceProperties) {
        StorageService storageService = null;
        log.info("StorageType={}", storageProperties.getType());
        switch (storageProperties.getType()) {
            case AzureStorageImpl:
                BlobServiceClient blobServiceClient = new BlobServiceClientBuilder()
                        .connectionString(
                                String.format("DefaultEndpointsProtocol=https;AccountName=%s;AccountKey=%s;EndpointSuffix=core.windows.net",
                                        azureStorageServiceProperties.getAccountName(),
                                        azureStorageServiceProperties.getAccountKey())
                        ).buildClient();

                storageService = AzureStorageServiceImpl.builder()
                        .blobServiceClient(blobServiceClient)
                        .gitService(new GitServiceImpl())
                        .registryHostname(openRegistryProperties.getHostname())
                        .presignedUrlExpirySeconds(azureStorageServiceProperties.getPresignedUrlExpirySeconds())
                        .presignedRedirectEnabled(azureStorageServiceProperties.isPresignedRedirectEnabled())
                        .build();
                break;
            case AwsStorageImpl:
                // Bounded pool/timeouts so a slow or unreachable S3 endpoint fails fast instead of
                // queuing registry request threads - see the module-download resilience design.
                SdkHttpClient s3HttpClient = ApacheHttpClient.builder()
                        .connectionAcquisitionTimeout(Duration.ofSeconds(awsStorageServiceProperties.getConnectionAcquisitionTimeoutSeconds()))
                        .connectionTimeout(Duration.ofSeconds(awsStorageServiceProperties.getConnectTimeoutSeconds()))
                        .socketTimeout(Duration.ofSeconds(awsStorageServiceProperties.getSocketTimeoutSeconds()))
                        .maxConnections(awsStorageServiceProperties.getMaxConnections())
                        .build();

                ClientOverrideConfiguration overrideConfiguration = ClientOverrideConfiguration.builder()
                        .apiCallAttemptTimeout(Duration.ofSeconds(awsStorageServiceProperties.getApiCallAttemptTimeoutSeconds()))
                        .apiCallTimeout(Duration.ofSeconds(awsStorageServiceProperties.getApiCallTimeoutSeconds()))
                        .retryPolicy(RetryPolicy.forRetryMode(RetryMode.STANDARD))
                        .build();

                AwsCredentialsProvider credentialsProvider = registryAwsCredentials(
                        awsStorageServiceProperties, () -> DefaultCredentialsProvider.builder().build());

                var s3ClientBuilder = S3Client.builder()
                        .httpClient(s3HttpClient)
                        .overrideConfiguration(overrideConfiguration)
                        .credentialsProvider(credentialsProvider);
                var s3PresignerBuilder = S3Presigner.builder()
                        .credentialsProvider(credentialsProvider);

                Supplier<Region> regionChain = () -> DefaultAwsRegionProviderChain.builder().build().getRegion();
                if (awsStorageServiceProperties.getEndpoint() != null && !awsStorageServiceProperties.getEndpoint().isBlank()) {
                    URI endpointUri = URI.create(awsStorageServiceProperties.getEndpoint().trim());
                    String signingRegion = awsStorageServiceProperties.getEndpointRegion() != null
                            && !awsStorageServiceProperties.getEndpointRegion().isBlank()
                            ? awsStorageServiceProperties.getEndpointRegion()
                            : awsStorageServiceProperties.getRegion();
                    Region endpointRegion = registryAwsRegion(signingRegion, regionChain);
                    log.info("Creating registry S3 client with custom endpoint {} and region {}", endpointUri, endpointRegion);

                    // Checksum behavior must be configured on the client only; setting it on
                    // S3Configuration as well makes the SDK throw at build time (#3528).
                    S3Configuration serviceConfiguration = S3Configuration.builder()
                            .pathStyleAccessEnabled(awsStorageServiceProperties.isPathStyleAccessEnabled())
                            .chunkedEncodingEnabled(awsStorageServiceProperties.isChunkedEncodingEnabled())
                            .build();

                    s3ClientBuilder
                            .region(endpointRegion)
                            .endpointOverride(endpointUri)
                            .serviceConfiguration(serviceConfiguration)
                            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                            .responseChecksumValidation(responseChecksumValidation(awsStorageServiceProperties.isChecksumValidationEnabled()));
                    s3PresignerBuilder
                            .region(endpointRegion)
                            .endpointOverride(endpointUri)
                            .serviceConfiguration(serviceConfiguration);
                } else {
                    Region region = registryAwsRegion(awsStorageServiceProperties.getRegion(), regionChain);
                    log.info("Creating registry S3 client for region {}", region);
                    s3ClientBuilder.region(region);
                    s3PresignerBuilder.region(region);
                }

                storageService = AwsStorageServiceImpl.builder()
                        .s3client(s3ClientBuilder.build())
                        .s3Presigner(s3PresignerBuilder.build())
                        .gitService(new GitServiceImpl())
                        .bucketName(awsStorageServiceProperties.getBucketName())
                        .registryHostname(openRegistryProperties.getHostname())
                        .presignedUrlExpirySeconds(awsStorageServiceProperties.getPresignedUrlExpirySeconds())
                        .presignedRedirectEnabled(awsStorageServiceProperties.isPresignedRedirectEnabled())
                        .build();
                break;
            case GcpStorageImpl:
                log.info("GCP Project: {}", gcpStorageServiceProperties.getProjectId());
                log.info("GCP Bucket: {}", gcpStorageServiceProperties.getBucketName());
                GoogleCredentials gcpCredentials = GcpStorageClients.credentials(gcpStorageServiceProperties.getCredentials());
                if (gcpStorageServiceProperties.isPresignedRedirectEnabled()) {
                    GcpStorageClients.requireUrlSigning(gcpCredentials);
                }

                storageService = GcpStorageServiceImpl.builder()
                        .bucketName(gcpStorageServiceProperties.getBucketName())
                        .storage(GcpStorageClients.storage(gcpCredentials, gcpStorageServiceProperties.getProjectId()))
                        .gitService(new GitServiceImpl())
                        .registryHostname(openRegistryProperties.getHostname())
                        .presignedUrlExpirySeconds(gcpStorageServiceProperties.getPresignedUrlExpirySeconds())
                        .presignedRedirectEnabled(gcpStorageServiceProperties.isPresignedRedirectEnabled())
                        .build();
                break;
            case Local:
                storageService = LocalStorageServiceImpl.builder()
                        .gitService(new GitServiceImpl())
                        .registryHostname(openRegistryProperties.getHostname())
                        .build();
                break;
            default:
                storageService = null;
        }
        return storageService;
    }

    static AwsCredentialsProvider registryAwsCredentials(
            AwsStorageServiceProperties props, Supplier<AwsCredentialsProvider> defaultSupplier) {
        boolean keyProvided = props.getAccessKey() != null && !props.getAccessKey().isBlank();
        boolean secretProvided = props.getSecretKey() != null && !props.getSecretKey().isBlank();
        if (props.isEnableRoleAuthentication() || (!keyProvided && !secretProvided)) {
            return defaultSupplier.get();
        }
        if (keyProvided != secretProvided) {
            throw new IllegalStateException("Registry AWS storage requires both accessKey and secretKey, or neither when using IRSA / Pod Identity");
        }
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(props.getAccessKey(), props.getSecretKey()));
    }

    static Region registryAwsRegion(String configuredRegion, Supplier<Region> regionSupplier) {
        if (configuredRegion != null && !configuredRegion.isBlank()) {
            return Region.of(configuredRegion.trim());
        }
        try {
            Region fallback = regionSupplier.get();
            if (fallback != null) {
                return fallback;
            }
            throw new IllegalStateException("Registry AWS region is not configured and could not be resolved from AWS_REGION");
        } catch (SdkClientException e) {
            throw new IllegalStateException("Registry AWS region is not configured and could not be resolved from AWS_REGION", e);
        }
    }

    static ResponseChecksumValidation responseChecksumValidation(boolean checksumValidationEnabled) {
        return checksumValidationEnabled
                ? ResponseChecksumValidation.WHEN_SUPPORTED
                : ResponseChecksumValidation.WHEN_REQUIRED;
    }
}
