package io.terrakube.api.plugin.storage.aws;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.plugin.storage.StorageRetryMetrics;
import io.terrakube.api.plugin.storage.StorageUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AwsRegistryObjectsTest {

    private static final String KEY = "providers/o/p/v/terraform-provider-x_1.0.0_linux_amd64.zip";

    @Mock
    S3Client s3Client;

    @TempDir
    Path tempDir;

    AwsStorageTypeServiceImpl service;

    @BeforeEach
    void setUp() {
        service = AwsStorageTypeServiceImpl.builder().s3client(s3Client).bucketName("bucket")
                .storageRetryMetrics(new StorageRetryMetrics(new SimpleMeterRegistry())).build();
    }

    @Test
    void writesAtTheBucketRootWithTheContentType() throws Exception {
        Path file = Files.writeString(tempDir.resolve("f.zip"), "zip");
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenReturn(PutObjectResponse.builder().build());

        service.writeRegistryObject(KEY, file, "application/zip");

        ArgumentCaptor<PutObjectRequest> request = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3Client).putObject(request.capture(), any(RequestBody.class));
        assertThat(request.getValue().bucket()).isEqualTo("bucket");
        assertThat(request.getValue().key()).isEqualTo(KEY);
        assertThat(request.getValue().contentType()).isEqualTo("application/zip");
        // Not the client's short default call timeouts: a large package needs minutes.
        assertThat(request.getValue().overrideConfiguration()).hasValueSatisfying(config ->
                assertThat(config.apiCallTimeout()).contains(java.time.Duration.ofSeconds(60)));
        assertThat(AwsStorageTypeServiceImpl.registryWriteTimeout(500L * 1024 * 1024))
                .isEqualTo(java.time.Duration.ofSeconds(560));
    }

    @Test
    void refusesKeysOutsideTheProviderPrefix() {
        assertThatThrownBy(() -> service.writeRegistryObject("registry/o/m/p/1.0.0/module.zip", tempDir, null))
                .isInstanceOf(IllegalArgumentException.class);
        verify(s3Client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    void existsAnswersFromAHeadRequest() {
        when(s3Client.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder().build());
        assertThat(service.registryObjectExists(KEY)).isTrue();
    }

    @Test
    void missingObjectDoesNotExist() {
        when(s3Client.headObject(any(HeadObjectRequest.class))).thenThrow(NoSuchKeyException.builder().build());
        assertThat(service.registryObjectExists(KEY)).isFalse();
    }

    @Test
    void notFoundStatusDoesNotExistButOtherErrorsThrow() {
        when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(404).build())
                .thenThrow(S3Exception.builder().statusCode(503).build());
        assertThat(service.registryObjectExists(KEY)).isFalse();
        assertThatThrownBy(() -> service.registryObjectExists(KEY)).isInstanceOf(StorageUnavailableException.class);
    }

    @Test
    void deletesEveryObjectUnderThePrefix() {
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(ListObjectsV2Response.builder()
                .contents(S3Object.builder().key("providers/o/p/v/a").build(), S3Object.builder().key("providers/o/p/v/b").build())
                .isTruncated(false).build());
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenReturn(DeleteObjectsResponse.builder().build());

        service.deleteRegistryObjects("providers/o/p/v/");

        ArgumentCaptor<ListObjectsV2Request> list = ArgumentCaptor.forClass(ListObjectsV2Request.class);
        verify(s3Client).listObjectsV2(list.capture());
        assertThat(list.getValue().prefix()).isEqualTo("providers/o/p/v/");
        ArgumentCaptor<DeleteObjectsRequest> delete = ArgumentCaptor.forClass(DeleteObjectsRequest.class);
        verify(s3Client).deleteObjects(delete.capture());
        assertThat(delete.getValue().delete().objects()).extracting("key")
                .containsExactly("providers/o/p/v/a", "providers/o/p/v/b");
    }
}
