package io.terrakube.registry.plugin.storage.configuration;

import io.terrakube.registry.service.git.GitService;

import io.terrakube.registry.configuration.OpenRegistryProperties;
import io.terrakube.registry.plugin.storage.StorageService;
import io.terrakube.registry.plugin.storage.aws.AwsStorageServiceImpl;
import io.terrakube.registry.plugin.storage.aws.AwsStorageServiceProperties;
import io.terrakube.registry.plugin.storage.azure.AzureStorageServiceProperties;
import io.terrakube.registry.plugin.storage.gcp.GcpStorageServiceProperties;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class StorageAutoConfigurationTest {

    @Test
    void responseChecksumValidationMapsFlagToSdkMode() {
        assertEquals(ResponseChecksumValidation.WHEN_SUPPORTED,
                StorageAutoConfiguration.responseChecksumValidation(true));
        assertEquals(ResponseChecksumValidation.WHEN_REQUIRED,
                StorageAutoConfiguration.responseChecksumValidation(false));
    }

    @Test
    void awsStorageUsesDefaultCredentialChainWhenStaticKeysAreOmitted() {
        StorageAutoConfiguration config = new StorageAutoConfiguration();
        OpenRegistryProperties registryProps = new OpenRegistryProperties();
        registryProps.setHostname("registry.example.com");
        StorageProperties storageProps = new StorageProperties();
        storageProps.setType(StorageType.AwsStorageImpl);

        AwsStorageServiceProperties awsProps = new AwsStorageServiceProperties();
        awsProps.setBucketName("test-bucket");
        awsProps.setRegion("us-east-1");
        awsProps.setAccessKey("");
        awsProps.setSecretKey("");
        awsProps.setEndpoint("");

        StorageService service = config.terraformOutput(
                registryProps,
                storageProps,
                new AzureStorageServiceProperties(),
                awsProps,
                new GcpStorageServiceProperties(),
                mock(GitService.class));

        AwsStorageServiceImpl awsService = assertInstanceOf(AwsStorageServiceImpl.class, service);
        S3Client s3Client = (S3Client) ReflectionTestUtils.getField(awsService, "s3client");
        assertInstanceOf(DefaultCredentialsProvider.class,
                s3Client.serviceClientConfiguration().credentialsProvider());
    }

    @Test
    void awsStorageSupportsCustomEndpointWithRoleAuthentication() {
        StorageAutoConfiguration config = new StorageAutoConfiguration();
        OpenRegistryProperties registryProps = new OpenRegistryProperties();
        registryProps.setHostname("registry.example.com");
        StorageProperties storageProps = new StorageProperties();
        storageProps.setType(StorageType.AwsStorageImpl);

        AwsStorageServiceProperties awsProps = new AwsStorageServiceProperties();
        awsProps.setBucketName("test-bucket");
        awsProps.setEnableRoleAuthentication(true);
        awsProps.setEndpoint("https://bucket.vpce-1234.s3.us-east-1.vpce.amazonaws.com");
        awsProps.setEndpointRegion("us-east-1");

        StorageService service = config.terraformOutput(
                registryProps,
                storageProps,
                new AzureStorageServiceProperties(),
                awsProps,
                new GcpStorageServiceProperties(),
                mock(GitService.class));

        AwsStorageServiceImpl awsService = assertInstanceOf(AwsStorageServiceImpl.class, service);
        S3Client s3Client = (S3Client) ReflectionTestUtils.getField(awsService, "s3client");
        assertInstanceOf(DefaultCredentialsProvider.class,
                s3Client.serviceClientConfiguration().credentialsProvider());
        assertEquals(URI.create("https://bucket.vpce-1234.s3.us-east-1.vpce.amazonaws.com"),
                s3Client.serviceClientConfiguration().endpointOverride().orElseThrow());
    }

    @Test
    void awsStorageFailsStartupOnIncompleteStaticCredentials() {
        StorageAutoConfiguration config = new StorageAutoConfiguration();
        OpenRegistryProperties registryProps = new OpenRegistryProperties();
        registryProps.setHostname("registry.example.com");
        StorageProperties storageProps = new StorageProperties();
        storageProps.setType(StorageType.AwsStorageImpl);

        AwsStorageServiceProperties awsProps = new AwsStorageServiceProperties();
        awsProps.setBucketName("test-bucket");
        awsProps.setRegion("us-east-1");
        awsProps.setAccessKey("AKIA_ONLY");
        awsProps.setSecretKey("");

        AzureStorageServiceProperties azureProps = new AzureStorageServiceProperties();
        GcpStorageServiceProperties gcpProps = new GcpStorageServiceProperties();

        assertThrows(IllegalStateException.class,
                () -> config.terraformOutput(registryProps, storageProps, azureProps, awsProps, gcpProps, mock(GitService.class)));
    }

    @Test
    void registryAwsCredentialsAndRegionSupportDefaultChain() {
        AwsCredentialsProvider defaultProvider = mock(AwsCredentialsProvider.class);

        AwsStorageServiceProperties blankProps = new AwsStorageServiceProperties();
        assertSame(defaultProvider, StorageAutoConfiguration.registryAwsCredentials(blankProps, () -> defaultProvider));

        AwsStorageServiceProperties staticProps = new AwsStorageServiceProperties();
        staticProps.setAccessKey("AKIA_REG");
        staticProps.setSecretKey("SECRET_REG");
        AwsCredentialsProvider resolved = StorageAutoConfiguration.registryAwsCredentials(staticProps, () -> defaultProvider);
        assertInstanceOf(StaticCredentialsProvider.class, resolved);
        assertEquals("AKIA_REG", resolved.resolveCredentials().accessKeyId());

        assertEquals(Region.AP_NORTHEAST_1,
                StorageAutoConfiguration.registryAwsRegion(" ap-northeast-1 ", () -> Region.US_EAST_1));
        assertEquals(Region.US_WEST_2,
                StorageAutoConfiguration.registryAwsRegion("", () -> Region.US_WEST_2));

        java.util.function.Supplier<Region> failingRegion = () -> {
            throw SdkClientException.create("No region");
        };
        assertThrows(IllegalStateException.class,
                () -> StorageAutoConfiguration.registryAwsRegion(null, failingRegion));
    }
}
