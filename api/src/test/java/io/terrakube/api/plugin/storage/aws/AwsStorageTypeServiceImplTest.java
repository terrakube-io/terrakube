package io.terrakube.api.plugin.storage.aws;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import io.terrakube.api.plugin.storage.StorageUnavailableException;
import io.terrakube.api.plugin.storage.model.ByteRange;
import io.terrakube.api.plugin.storage.model.PresignedUrl;
import io.terrakube.api.plugin.storage.model.StepOutputStream;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AwsStorageTypeServiceImplTest {

    @Mock
    private S3Client s3Client;

    private AwsStorageTypeServiceImpl awsStorageTypeService;
    private final String bucketName = "test-bucket";

    @BeforeEach
    void setUp() {
        awsStorageTypeService = AwsStorageTypeServiceImpl.builder()
                .s3client(s3Client)
                .bucketName(bucketName)
                .storageRetryMetrics(new io.terrakube.api.plugin.storage.StorageRetryMetrics(
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()))
                .build();
    }

    @Test
    void boundsCurrentStateEvenWhenTheServerIgnoresRange() {
        var body = new ByteArrayInputStream(new byte[100]);
        var response = new ResponseInputStream<>(GetObjectResponse.builder().build(), body);
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class))).thenReturn(response);

        assertEquals(5, awsStorageTypeService.readCurrentStatePrefix("org1", "ws1", 5).length);
        assertEquals(95, body.available());
        verify(s3Client).getObject(argThat((GetObjectRequest r) ->
                "bytes=0-4".equals(r.range()) && "tfstate/org1/ws1/terraform.tfstate".equals(r.key())),
                any(ResponseTransformer.class));
    }

    @Test
    void testGetStepOutput() {
        String orgId = "org1";
        String jobId = "job1";
        String stepId = "step1";
        byte[] expectedData = "output data".getBytes();

        ResponseBytes<GetObjectResponse> responseBytes = mock(ResponseBytes.class);
        when(responseBytes.asByteArray()).thenReturn(expectedData);
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class))).thenReturn(responseBytes);

        byte[] result = awsStorageTypeService.getStepOutput(orgId, jobId, stepId);

        assertArrayEquals(expectedData, result);
        verify(s3Client).getObject(argThat((GetObjectRequest request) ->
                request.bucket().equals(bucketName) &&
                request.key().equals("tfoutput/org1/job1/step1.tfoutput")
        ), any(ResponseTransformer.class));
    }

    @Test
    void getStepOutputStreamReturnsContentAndLength() {
        GetObjectResponse response = GetObjectResponse.builder().contentLength(11L).build();
        ResponseInputStream<GetObjectResponse> ris =
                new ResponseInputStream<>(response, new ByteArrayInputStream("hello world".getBytes()));
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class))).thenReturn(ris);

        StepOutputStream result = awsStorageTypeService.getStepOutputStream("org1", "job1", "step1", null);

        assertTrue(result.isExists());
        assertFalse(result.isPartial());
        assertEquals(11L, result.getContentLength());
    }

    @Test
    void getStepOutputStreamReturnsMissingOnNoSuchKey() {
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class)))
                .thenThrow(NoSuchKeyException.builder().build());

        StepOutputStream result = awsStorageTypeService.getStepOutputStream("org1", "job1", "step1", null);

        assertFalse(result.isExists());
    }

    @Test
    void getStepOutputStreamPassesRangeToS3AndReportsContentRange() {
        GetObjectResponse response = GetObjectResponse.builder()
                .contentLength(100L).contentRange("bytes 900-999/1000").build();
        ResponseInputStream<GetObjectResponse> ris =
                new ResponseInputStream<>(response, new ByteArrayInputStream(new byte[100]));
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class))).thenReturn(ris);

        ByteRange range = ByteRange.parse("bytes=-100").orElseThrow();
        StepOutputStream result = awsStorageTypeService.getStepOutputStream("org1", "job1", "step1", range);

        assertTrue(result.isPartial());
        assertEquals("bytes 900-999/1000", result.getContentRange());
        assertEquals(1000L, result.getTotalLength());
        verify(s3Client).getObject(argThat((GetObjectRequest r) -> "bytes=-100".equals(r.range())),
                any(ResponseTransformer.class));
    }

    @Test
    void testGetTerraformPlan() {
        byte[] expectedData = "plan data".getBytes();
        ResponseBytes<GetObjectResponse> responseBytes = mock(ResponseBytes.class);
        when(responseBytes.asByteArray()).thenReturn(expectedData);
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class))).thenReturn(responseBytes);

        byte[] result = awsStorageTypeService.getTerraformPlan("org1", "ws1", "job1", "step1");

        assertArrayEquals(expectedData, result);
        verify(s3Client).getObject(argThat((GetObjectRequest request) ->
                request.key().equals("tfstate/org1/ws1/job1/step1/terraformLibrary.tfPlan")
        ), any(ResponseTransformer.class));
    }

    @Test
    void testUploadTerraformStateJson() {
        String stateJson = "{\"status\":\"ok\"}";
        awsStorageTypeService.uploadTerraformStateJson("org1", "ws1", stateJson, "hist1");

        verify(s3Client).putObject(argThat((PutObjectRequest request) ->
                request.bucket().equals(bucketName) &&
                request.key().equals("tfstate/org1/ws1/state/hist1.json")
        ), any(RequestBody.class));
    }

    @Test
    void testUploadState() {
        String state = "state content";
        awsStorageTypeService.uploadState("org1", "ws1", state, "hist1");

        verify(s3Client, times(2)).putObject(any(PutObjectRequest.class), any(RequestBody.class));
        verify(s3Client).putObject(argThat((PutObjectRequest request) ->
                request.key().equals("tfstate/org1/ws1/terraform.tfstate")
        ), any(RequestBody.class));
        verify(s3Client).putObject(argThat((PutObjectRequest request) ->
                request.key().equals("tfstate/org1/ws1/state/hist1.raw.json")
        ), any(RequestBody.class));
    }

    @Test
    void testSaveContext() {
        String context = "{\"key\":\"val\"}";
        awsStorageTypeService.saveContext(123, context);

        verify(s3Client).putObject(argThat((PutObjectRequest request) ->
                request.key().equals("tfoutput/context/123/context.json")
        ), any(RequestBody.class));
    }

    @Test
    void testGetContext() {
        byte[] contextData = "{\"key\":\"val\"}".getBytes(StandardCharsets.UTF_8);
        ResponseBytes<GetObjectResponse> responseBytes = mock(ResponseBytes.class);
        when(responseBytes.asByteArray()).thenReturn(contextData);
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class))).thenReturn(responseBytes);

        String result = awsStorageTypeService.getContext(123);

        assertEquals("{\"key\":\"val\"}", result);
    }

    @Test
    void testGetContextEmpty() {
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class))).thenThrow(NoSuchKeyException.builder().build());

        String result = awsStorageTypeService.getContext(123);

        assertEquals("{}", result);
    }

    @Test
    void readThrowsStorageUnavailableAfterRetryingAGenuineFailure() {
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class)))
                .thenThrow(S3Exception.builder().message("Service unavailable").build());

        assertThrows(io.terrakube.api.plugin.storage.StorageUnavailableException.class,
                () -> awsStorageTypeService.getContext(123));

        verify(s3Client, times(3)).getObject(any(GetObjectRequest.class), any(ResponseTransformer.class));
    }

    @Test
    void writeThrowsStorageUnavailableAfterRetryingAGenuineFailure() {
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
                .thenThrow(S3Exception.builder().message("Service unavailable").build());

        assertThrows(io.terrakube.api.plugin.storage.StorageUnavailableException.class,
                () -> awsStorageTypeService.saveContext(123, "{}"));

        verify(s3Client, times(3)).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    void createContentFileUploadsFromATempFileAndDeletesIt() throws IOException {
        byte[] data = "content".getBytes(StandardCharsets.UTF_8);
        RequestBody[] uploaded = new RequestBody[1];
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(invocation -> {
            uploaded[0] = invocation.getArgument(1);
            try (InputStream in = uploaded[0].contentStreamProvider().newStream()) {
                assertArrayEquals(data, in.readAllBytes());
            }
            return PutObjectResponse.builder().build();
        });

        awsStorageTypeService.createContentFile("content1", new ByteArrayInputStream(data));

        verify(s3Client).putObject(argThat((PutObjectRequest request) ->
                request.bucket().equals(bucketName) &&
                request.key().equals("content/content1/terraformContent.tar.gz") &&
                request.contentType().equals("application/gzip")
        ), any(RequestBody.class));
        // The body was backed by the temp file, which is gone now.
        assertThrows(Exception.class, () -> uploaded[0].contentStreamProvider().newStream().close());
    }

    @Test
    void createContentFileRetriesATransientFailureFromTheSpooledFile() {
        byte[] data = "content".getBytes(StandardCharsets.UTF_8);
        List<byte[]> attempts = new ArrayList<>();
        RequestBody[] uploaded = new RequestBody[1];
        when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(invocation -> {
            uploaded[0] = invocation.getArgument(1);
            try (InputStream in = uploaded[0].contentStreamProvider().newStream()) {
                attempts.add(in.readAllBytes());
            }
            if (attempts.size() == 1) {
                throw new RuntimeException("connection reset");
            }
            return PutObjectResponse.builder().build();
        });

        awsStorageTypeService.createContentFile("content1", new ByteArrayInputStream(data));

        assertEquals(2, attempts.size());
        assertArrayEquals(data, attempts.get(1));
        assertThrows(Exception.class, () -> uploaded[0].contentStreamProvider().newStream().close());
    }

    @Test
    void createContentFileFailsWithoutUploadingWhenTheRequestBodyCannotBeRead() {
        InputStream failing = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        };

        StorageUnavailableException e = assertThrows(StorageUnavailableException.class,
                () -> awsStorageTypeService.createContentFile("content1", failing));

        assertEquals("Unable to read uploaded content for content1", e.getMessage());
        verifyNoInteractions(s3Client);
    }

    @Test
    void deletingAModuleRemovesAllPagesUnderItsExactProviderPrefix() {
        String prefix = "registry/org/mod/aws/";
        String[] firstPage = java.util.stream.IntStream.range(0, 1000)
                .mapToObj(i -> prefix + "1.0." + i + "/module.zip").toArray(String[]::new);
        String last = prefix + "2.0.0/row/commit/folder/module.zip";
        var firstRequest = ListObjectsV2Request.builder().bucket(bucketName).prefix(prefix).build();
        var nextRequest = firstRequest.toBuilder().continuationToken("next").build();
        when(s3Client.listObjectsV2(firstRequest)).thenReturn(page(true, "next", firstPage));
        when(s3Client.listObjectsV2(nextRequest)).thenReturn(page(false, null, last));
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenReturn(DeleteObjectsResponse.builder().build());

        awsStorageTypeService.deleteModuleStorage("org", "mod", "aws");

        verify(s3Client).listObjectsV2(firstRequest);
        verify(s3Client).listObjectsV2(nextRequest);
        verify(s3Client).deleteObjects(argThat((DeleteObjectsRequest request) ->
                bucketName.equals(request.bucket()) && deletesExactly(request, firstPage)));
        verify(s3Client).deleteObjects(argThat((DeleteObjectsRequest request) ->
                bucketName.equals(request.bucket()) && deletesExactly(request, last)));
        verifyNoMoreInteractions(s3Client);
    }

    @Test
    void deleteModuleVersionStorageDeletesEveryArchiveOfTheFolderAndTheEarlierOne() {
        String folder = "registry/org/mod/prov/1.0.0/row/commit/";
        // More than one listing returns.
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(
                ListObjectsV2Response.builder().contents(S3Object.builder().key(folder + "a/module.zip").build())
                        .isTruncated(true).nextContinuationToken("next").build(),
                ListObjectsV2Response.builder().contents(S3Object.builder().key(folder + "b/module.zip").build()).build());
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenReturn(DeleteObjectsResponse.builder().build());

        awsStorageTypeService.deleteModuleVersionStorage("org", "mod", "prov", "1.0.0", "1.0.0/row/commit");

        verify(s3Client).listObjectsV2(ListObjectsV2Request.builder().bucket(bucketName).prefix(folder).build());
        verify(s3Client).listObjectsV2(ListObjectsV2Request.builder().bucket(bucketName).prefix(folder)
                .continuationToken("next").build());
        verify(s3Client).deleteObjects(argThat((DeleteObjectsRequest request) -> bucketName.equals(request.bucket()) && deletesExactly(request, folder + "a/module.zip")));
        verify(s3Client).deleteObjects(argThat((DeleteObjectsRequest request) -> bucketName.equals(request.bucket()) && deletesExactly(request, folder + "b/module.zip")));
        verify(s3Client).deleteObject(DeleteObjectRequest.builder().bucket(bucketName)
                .key("registry/org/mod/prov/1.0.0/module.zip").build());
        verifyNoMoreInteractions(s3Client);
    }

    @Test
    void testMigrateToOrganization() {
        S3Object s3Object = S3Object.builder().key("tfstate/org1/ws1/file1").build();
        ListObjectsV2Response listResponse = ListObjectsV2Response.builder()
                .contents(Collections.singletonList(s3Object))
                .build();
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(listResponse);

        boolean result = awsStorageTypeService.migrateToOrganization("org1", "ws1", "org2");

        assertTrue(result);
        verify(s3Client).copyObject(argThat((CopyObjectRequest request) ->
                request.copySource().equals(bucketName + "/tfstate/org1/ws1/file1") &&
                request.key().equals("tfstate/org2/ws1/file1")
        ));
    }

    @Test
    void testPolicyEvaluationLifecycle() {
        String uri = "policy-evaluations/123/violations.json";
        String json = "{\"violations\":[]}";

        awsStorageTypeService.uploadPolicyEvaluation(uri, json);
        verify(s3Client).putObject(argThat((PutObjectRequest req) ->
                req.bucket().equals(bucketName) && req.key().equals(uri)), any(RequestBody.class));

        ResponseBytes<GetObjectResponse> responseBytes = mock(ResponseBytes.class);
        when(responseBytes.asByteArray()).thenReturn(json.getBytes(StandardCharsets.UTF_8));
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class))).thenReturn(responseBytes);

        String retrieved = awsStorageTypeService.getPolicyEvaluation(uri);
        assertEquals(json, retrieved);

        awsStorageTypeService.deletePolicyEvaluation(uri);
        verify(s3Client).deleteObject(argThat((DeleteObjectRequest req) ->
                req.bucket().equals(bucketName) && req.key().equals(uri)));
    }

    @Test
    void testSpooledContextPatchLifecycle() {
        String orgId = "org1";
        String jobId = "job1";
        String stepId = "step1";
        String phase = "plan";
        String key = "context-spool/org1/job1/step1-plan.json.gz";
        byte[] data = "dummy-gzipped-bytes".getBytes(StandardCharsets.UTF_8);

        // 1. Get
        ResponseBytes<GetObjectResponse> responseBytes = mock(ResponseBytes.class);
        when(responseBytes.asByteArray()).thenReturn(data);
        when(s3Client.getObject(argThat((GetObjectRequest req) -> req != null && key.equals(req.key())), any(ResponseTransformer.class)))
                .thenReturn(responseBytes);

        byte[] retrieved = awsStorageTypeService.getSpooledContextPatch(orgId, jobId, stepId, phase);
        assertArrayEquals(data, retrieved);

        // 2. Has
        when(s3Client.headObject(argThat((HeadObjectRequest req) -> req != null && key.equals(req.key()))))
                .thenReturn(HeadObjectResponse.builder().build());
        assertTrue(awsStorageTypeService.hasSpooledContextPatch(orgId, jobId, stepId, phase));

        // 3. Delete
        awsStorageTypeService.deleteSpooledContextPatch(orgId, jobId, stepId, phase);
        verify(s3Client).deleteObject(argThat((DeleteObjectRequest req) -> req != null && key.equals(req.key())));

        // 4. Missing key returns null / false
        when(s3Client.headObject(argThat((HeadObjectRequest req) -> req != null && key.equals(req.key()))))
                .thenThrow(NoSuchKeyException.builder().message("not found").build());
        assertFalse(awsStorageTypeService.hasSpooledContextPatch(orgId, jobId, stepId, phase));
    }

    // ----- plan artifacts (plan-artifacts/<organization>/<workspace>/<job>/<step>/plan-artifacts.tar.gz)

    private ListObjectsV2Response page(boolean truncated, String token, String... keys) {
        return ListObjectsV2Response.builder()
                .contents(java.util.Arrays.stream(keys).map(key -> S3Object.builder().key(key).build()).toList())
                .isTruncated(truncated)
                .nextContinuationToken(token)
                .build();
    }

    private static boolean deletesExactly(DeleteObjectsRequest request, String... keys) {
        return request.delete().objects().stream().map(ObjectIdentifier::key).toList().equals(List.of(keys));
    }

    @Test
    void deletingAJobsArtifactsRemovesOnlyThatJobsPrefix() {
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
                .thenReturn(page(false, null, "plan-artifacts/org1/ws1/12/step-a/plan-artifacts.tar.gz"));
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenReturn(DeleteObjectsResponse.builder().build());

        awsStorageTypeService.deleteJobArtifacts("org1", "ws1", 12);

        ArgumentCaptor<ListObjectsV2Request> listed = ArgumentCaptor.forClass(ListObjectsV2Request.class);
        verify(s3Client).listObjectsV2(listed.capture());
        // the trailing slash stops job 12 from also matching job 120
        assertEquals("plan-artifacts/org1/ws1/12/", listed.getValue().prefix());
        verify(s3Client).deleteObjects(argThat((DeleteObjectsRequest request) ->
                deletesExactly(request, "plan-artifacts/org1/ws1/12/step-a/plan-artifacts.tar.gz")));
    }

    @Test
    void deletingAJobsArtifactsWhenThereAreNoneIsHarmless() {
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(page(false, null));

        awsStorageTypeService.deleteJobArtifacts("org1", "ws1", 12);

        verify(s3Client, never()).deleteObjects(any(DeleteObjectsRequest.class));
    }

    @Test
    void aPageOfArtifactsIsDeletedWithOneBatchRequest() {
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(page(false, null,
                "plan-artifacts/org1/ws1/1/a/plan-artifacts.tar.gz",
                "plan-artifacts/org1/ws1/2/a/plan-artifacts.tar.gz",
                "plan-artifacts/org1/ws1/3/a/plan-artifacts.tar.gz"));
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenReturn(DeleteObjectsResponse.builder().build());

        awsStorageTypeService.deleteJobArtifacts("org1", "ws1", 1);

        verify(s3Client, times(1)).deleteObjects(any(DeleteObjectsRequest.class));
        verify(s3Client, never()).deleteObject(any(DeleteObjectRequest.class));
    }

    @Test
    void aBatchDeleteThatReportsErrorsIsNotTreatedAsDeleted() {
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
                .thenReturn(page(false, null, "plan-artifacts/org1/ws1/1/a/plan-artifacts.tar.gz"));
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenReturn(DeleteObjectsResponse.builder()
                .errors(S3Error.builder().key("plan-artifacts/org1/ws1/1/a/plan-artifacts.tar.gz").code("AccessDenied").message("denied").build())
                .build());

        assertThrows(IllegalStateException.class, () -> awsStorageTypeService.deleteJobArtifacts("org1", "ws1", 1));
    }

    @Test
    void deletingAWorkspaceAlsoRemovesItsArtifactsAcrossEveryPage() {
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(invocation -> {
            ListObjectsV2Request request = invocation.getArgument(0);
            if (request.prefix().equals("tfstate/org1/ws1/")) {
                return page(false, null);
            }
            return request.continuationToken() == null
                    ? page(true, "next", "plan-artifacts/org1/ws1/1/s/plan-artifacts.tar.gz")
                    : page(false, null, "plan-artifacts/org1/ws1/2/s/plan-artifacts.tar.gz");
        });

        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenReturn(DeleteObjectsResponse.builder().build());

        awsStorageTypeService.deleteWorkspaceStateData("org1", "ws1");

        verify(s3Client).deleteObjects(argThat((DeleteObjectsRequest request) -> deletesExactly(request, "plan-artifacts/org1/ws1/1/s/plan-artifacts.tar.gz")));
        verify(s3Client).deleteObjects(argThat((DeleteObjectsRequest request) -> deletesExactly(request, "plan-artifacts/org1/ws1/2/s/plan-artifacts.tar.gz")));
        verify(s3Client).listObjectsV2(argThat((ListObjectsV2Request request) -> "plan-artifacts/org1/ws1/".equals(request.prefix()) && "next".equals(request.continuationToken())));
    }

    @Test
    void listsAllPagesOfTheOutputPartsOfAStep() {
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(
                ListObjectsV2Response.builder().isTruncated(true).nextContinuationToken("next").contents(
                        S3Object.builder().key("tfoutput/org1/job1/step1.parts/000001.part").size(5L).build()).build(),
                ListObjectsV2Response.builder().isTruncated(false).contents(
                        S3Object.builder().key("tfoutput/org1/job1/step1.parts/000002.part").size(7L).build()).build());

        var parts = awsStorageTypeService.listStepOutputParts("org1", "job1", "step1");

        assertEquals(List.of(new io.terrakube.api.plugin.storage.model.StepOutputPart("000001.part", 5),
                new io.terrakube.api.plugin.storage.model.StepOutputPart("000002.part", 7)), parts);
        ArgumentCaptor<ListObjectsV2Request> requests = ArgumentCaptor.forClass(ListObjectsV2Request.class);
        verify(s3Client, times(2)).listObjectsV2(requests.capture());
        assertEquals("tfoutput/org1/job1/step1.parts/", requests.getAllValues().get(0).prefix());
        assertNull(requests.getAllValues().get(0).continuationToken());
        assertEquals("next", requests.getAllValues().get(1).continuationToken());
    }

    @Test
    void anOutputPartNameThatIsNotGeneratedIsRefusedBeforeStorageIsAsked() {
        assertThrows(IOException.class, () -> awsStorageTypeService.openStepOutputPart("org1", "job1", "step1", "../../state/terraform.tfstate", 0, 4));
        assertThrows(IOException.class, () -> awsStorageTypeService.openStepOutputPart("org1", "job1", "step1", null, 0, 4));

        verify(s3Client, never()).getObject(any(GetObjectRequest.class), any(ResponseTransformer.class));
    }

    @Test
    void opensARangeOfOneOutputPart() throws IOException {
        ResponseInputStream<GetObjectResponse> ris = new ResponseInputStream<>(
                GetObjectResponse.builder().contentLength(4L).build(), new ByteArrayInputStream("3456".getBytes()));
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class))).thenReturn(ris);

        try (InputStream in = awsStorageTypeService.openStepOutputPart("org1", "job1", "step1", "000002.part", 3, 4)) {
            assertEquals("3456", new String(in.readAllBytes()));
        }

        verify(s3Client).getObject(argThat((GetObjectRequest r) ->
                r.bucket().equals(bucketName)
                        && r.key().equals("tfoutput/org1/job1/step1.parts/000002.part")
                        && "bytes=3-6".equals(r.range())), any(ResponseTransformer.class));
    }

    @Test
    void deletingTheOutputOfAJobRemovesEveryPageIncludingTheParts() {
        when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(
                ListObjectsV2Response.builder().isTruncated(true).nextContinuationToken("next").contents(
                        S3Object.builder().key("tfoutput/org1/7/step1.parts/000001.part").build()).build(),
                ListObjectsV2Response.builder().isTruncated(false).contents(
                        S3Object.builder().key("tfoutput/org1/7/step1.tfoutput").build()).build(),
                ListObjectsV2Response.builder().isTruncated(false).build());
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenReturn(DeleteObjectsResponse.builder().build());

        awsStorageTypeService.deleteWorkspaceOutputData("org1", List.of(7));

        ArgumentCaptor<DeleteObjectsRequest> deleted = ArgumentCaptor.forClass(DeleteObjectsRequest.class);
        verify(s3Client, times(2)).deleteObjects(deleted.capture());
        assertEquals("tfoutput/org1/7/step1.parts/000001.part", deleted.getAllValues().get(0).delete().objects().get(0).key());
        assertEquals("tfoutput/org1/7/step1.tfoutput", deleted.getAllValues().get(1).delete().objects().get(0).key());
    }

    @Test
    void testCurrentTerraformStateLifecycle() {
        byte[] stateData = "{\"version\":4}".getBytes(StandardCharsets.UTF_8);

        awsStorageTypeService.saveCurrentTerraformState("org1", "ws1", stateData);
        verify(s3Client).putObject(argThat((PutObjectRequest request) ->
                request.bucket().equals(bucketName)
                        && request.key().equals("tfstate/org1/ws1/terraform.tfstate")
                        && "application/json".equals(request.contentType())
        ), any(RequestBody.class));

        ResponseBytes<GetObjectResponse> responseBytes = mock(ResponseBytes.class);
        when(responseBytes.asByteArray()).thenReturn(stateData);
        when(s3Client.getObject(any(GetObjectRequest.class), any(ResponseTransformer.class))).thenReturn(responseBytes);

        assertArrayEquals(stateData, awsStorageTypeService.getCurrentTerraformState("org1", "ws1"));

        awsStorageTypeService.deleteCurrentTerraformState("org1", "ws1");
        verify(s3Client).deleteObject(argThat((DeleteObjectRequest request) ->
                request.bucket().equals(bucketName)
                        && request.key().equals("tfstate/org1/ws1/terraform.tfstate")
        ));
    }

    @Test
    void savesAndReadsPlanPlanJsonStepOutputAndParts() {
        byte[] plan = "plan".getBytes(StandardCharsets.UTF_8);
        byte[] json = "{\"v\":1}".getBytes(StandardCharsets.UTF_8);
        awsStorageTypeService.saveTerraformPlan("org1", "ws1", "10", "step1", new ByteArrayInputStream(plan), plan.length);
        awsStorageTypeService.saveTerraformPlanJson("org1", "ws1", "10", "step1", new ByteArrayInputStream(json), json.length);
        awsStorageTypeService.saveStepOutput("org1", "10", "step1", new ByteArrayInputStream("out".getBytes(StandardCharsets.UTF_8)), 3);
        awsStorageTypeService.saveStepOutputPart("org1", "10", "step1", 2, new ByteArrayInputStream("part".getBytes(StandardCharsets.UTF_8)), 4);

        verify(s3Client).putObject(argThat((PutObjectRequest r) ->
                "tfstate/org1/ws1/10/step1/terraformLibrary.tfPlan".equals(r.key())), any(RequestBody.class));
        verify(s3Client).putObject(argThat((PutObjectRequest r) ->
                "tfstate/org1/ws1/10/step1/terraformLibrary.tfPlan.json".equals(r.key())), any(RequestBody.class));
        verify(s3Client).putObject(argThat((PutObjectRequest r) ->
                "tfoutput/org1/10/step1.tfoutput".equals(r.key())), any(RequestBody.class));
        verify(s3Client).putObject(argThat((PutObjectRequest r) ->
                "tfoutput/org1/10/step1.parts/000002.part".equals(r.key())), any(RequestBody.class));

        ResponseBytes<GetObjectResponse> jsonResp = mock(ResponseBytes.class);
        when(jsonResp.asByteArray()).thenReturn(json);
        when(s3Client.getObject(argThat((GetObjectRequest r) -> r != null
                && "tfstate/org1/ws1/10/step1/terraformLibrary.tfPlan.json".equals(r.key())), any(ResponseTransformer.class)))
                .thenReturn(jsonResp);
        assertArrayEquals(json, awsStorageTypeService.getTerraformPlanJson("org1", "ws1", "10", "step1"));

        awsStorageTypeService.deleteStepOutputPart("org1", "10", "step1", 2);
        verify(s3Client).deleteObject(argThat((DeleteObjectRequest r) ->
                "tfoutput/org1/10/step1.parts/000002.part".equals(r.key())));

        when(s3Client.listObjectsV2(argThat((ListObjectsV2Request r) -> r != null
                && "tfoutput/org1/10/step1.parts/".equals(r.prefix()))))
                .thenReturn(page(false, null, "tfoutput/org1/10/step1.parts/000001.part"));
        when(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).thenReturn(DeleteObjectsResponse.builder().build());
        awsStorageTypeService.deleteStepOutputParts("org1", "10", "step1");
        verify(s3Client).deleteObjects(argThat((DeleteObjectsRequest r) ->
                deletesExactly(r, "tfoutput/org1/10/step1.parts/000001.part")));
    }

    @Test
    void generatesPresignedUrlsAndHandlesStreamingArtifacts() throws Exception {
        // Without presigner -> Optional.empty()
        assertTrue(awsStorageTypeService.generateArtifactUploadUrl("org1", "ws1", 12, Duration.ofMinutes(15)).isEmpty());
        assertTrue(awsStorageTypeService.generateArtifactDownloadUrl("org1", "ws1", 12, Duration.ofMinutes(15)).isEmpty());

        S3Presigner presigner = mock(S3Presigner.class);
        AwsStorageTypeServiceImpl withPresigner = AwsStorageTypeServiceImpl.builder()
                .s3client(s3Client)
                .s3Presigner(presigner)
                .bucketName(bucketName)
                .storageRetryMetrics(new io.terrakube.api.plugin.storage.StorageRetryMetrics(
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()))
                .build();

        PresignedPutObjectRequest putPresigned = mock(PresignedPutObjectRequest.class);
        when(putPresigned.url()).thenReturn(URI.create("https://s3.example.com/upload?sig=1").toURL());
        when(putPresigned.signedHeaders()).thenReturn(Map.of(
                "Host", List.of("s3.example.com"),
                "Content-Type", List.of("application/gzip")));
        when(putPresigned.expiration()).thenReturn(Instant.ofEpochSecond(1_800_000_000L));
        when(presigner.presignPutObject(any(PutObjectPresignRequest.class))).thenReturn(putPresigned);

        Optional<PresignedUrl> uploadUrl = withPresigner.generateArtifactUploadUrl("org1", "ws1", 12, Duration.ofMinutes(15));
        assertTrue(uploadUrl.isPresent());
        assertEquals("PUT", uploadUrl.get().method());
        assertFalse(uploadUrl.get().headers().containsKey("Host"));
        assertEquals("application/gzip", uploadUrl.get().headers().get("Content-Type"));

        PresignedGetObjectRequest getPresigned = mock(PresignedGetObjectRequest.class);
        when(getPresigned.url()).thenReturn(URI.create("https://s3.example.com/download?sig=2").toURL());
        when(getPresigned.signedHeaders()).thenReturn(Map.of("Host", List.of("s3.example.com")));
        when(getPresigned.expiration()).thenReturn(Instant.ofEpochSecond(1_800_000_000L));
        when(presigner.presignGetObject(any(GetObjectPresignRequest.class))).thenReturn(getPresigned);

        Optional<PresignedUrl> downloadUrl = withPresigner.generateArtifactDownloadUrl("org1", "ws1", 12, Duration.ofMinutes(15));
        assertTrue(downloadUrl.isPresent());
        assertEquals("GET", downloadUrl.get().method());

        byte[] bundle = "tarball".getBytes(StandardCharsets.UTF_8);
        withPresigner.saveJobArtifactsStream("org1", "ws1", 12, new ByteArrayInputStream(bundle), bundle.length);
        verify(s3Client).putObject(argThat((PutObjectRequest r) ->
                "plan-artifacts/org1/ws1/12/plan-artifacts.tar.gz".equals(r.key())), any(RequestBody.class));

        ResponseInputStream<GetObjectResponse> stream = new ResponseInputStream<>(
                GetObjectResponse.builder().contentLength((long) bundle.length).build(),
                new ByteArrayInputStream(bundle));
        when(s3Client.getObject(argThat((GetObjectRequest r) -> r != null
                && "plan-artifacts/org1/ws1/12/plan-artifacts.tar.gz".equals(r.key())), any(ResponseTransformer.class)))
                .thenReturn(stream);
        try (InputStream in = withPresigner.openJobArtifactsStream("org1", "ws1", 12).orElseThrow()) {
            assertArrayEquals(bundle, in.readAllBytes());
        }

        when(s3Client.getObject(argThat((GetObjectRequest r) -> r != null
                && "plan-artifacts/org1/ws1/99/plan-artifacts.tar.gz".equals(r.key())), any(ResponseTransformer.class)))
                .thenThrow(NoSuchKeyException.builder().build());
        assertTrue(withPresigner.openJobArtifactsStream("org1", "ws1", 99).isEmpty());
    }

    @Test
    void usesStepScopedArtifactKeysWithLegacyFallbackAndExtendedTimeouts() throws Exception {
        S3Presigner presigner = mock(S3Presigner.class);
        AwsStorageTypeServiceImpl withPresigner = AwsStorageTypeServiceImpl.builder()
                .s3client(s3Client)
                .s3Presigner(presigner)
                .bucketName(bucketName)
                .storageRetryMetrics(new io.terrakube.api.plugin.storage.StorageRetryMetrics(
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()))
                .build();

        PresignedPutObjectRequest putPresigned = mock(PresignedPutObjectRequest.class);
        when(putPresigned.url()).thenReturn(URI.create("https://s3.example.com/upload-step?sig=1").toURL());
        when(putPresigned.signedHeaders()).thenReturn(Map.of("Content-Type", List.of("application/gzip")));
        when(putPresigned.expiration()).thenReturn(Instant.ofEpochSecond(1_800_000_000L));
        when(presigner.presignPutObject(argThat((PutObjectPresignRequest req) -> req != null
                && "plan-artifacts/org1/ws1/12/step-1/plan-artifacts.tar.gz".equals(req.putObjectRequest().key()))))
                .thenReturn(putPresigned);

        Optional<PresignedUrl> uploadUrl = withPresigner.generateArtifactUploadUrl(
                "org1", "ws1", 12, "step-1", Duration.ofMinutes(15));
        assertTrue(uploadUrl.isPresent());
        assertEquals("https://s3.example.com/upload-step?sig=1", uploadUrl.get().url());

        // Stream upload sets >= 60s per-request override timeout instead of default short S3 timeout
        byte[] bundle = "tarball".getBytes(StandardCharsets.UTF_8);
        withPresigner.saveJobArtifactsStream("org1", "ws1", 12, "step-1", new ByteArrayInputStream(bundle), bundle.length);
        verify(s3Client).putObject(argThat((PutObjectRequest r) ->
                "plan-artifacts/org1/ws1/12/step-1/plan-artifacts.tar.gz".equals(r.key())
                        && r.overrideConfiguration().isPresent()
                        && r.overrideConfiguration().get().apiCallTimeout().orElseThrow().getSeconds() >= 60),
                any(RequestBody.class));

        // 6-segment miss falls back to 5-segment legacy key and sets 10-minute stream read timeout
        ResponseInputStream<GetObjectResponse> legacyStream = new ResponseInputStream<>(
                GetObjectResponse.builder().contentLength((long) bundle.length).build(),
                new ByteArrayInputStream(bundle));
        when(s3Client.getObject(argThat((GetObjectRequest r) -> r != null
                && "plan-artifacts/org1/ws1/12/step-1/plan-artifacts.tar.gz".equals(r.key())
                && r.overrideConfiguration().isPresent()
                && r.overrideConfiguration().get().apiCallTimeout().orElseThrow().equals(Duration.ofMinutes(10))),
                any(ResponseTransformer.class)))
                .thenThrow(NoSuchKeyException.builder().build());
        when(s3Client.getObject(argThat((GetObjectRequest r) -> r != null
                && "plan-artifacts/org1/ws1/12/plan-artifacts.tar.gz".equals(r.key())),
                any(ResponseTransformer.class)))
                .thenReturn(legacyStream);

        try (InputStream in = withPresigner.openJobArtifactsStream("org1", "ws1", 12, "step-1").orElseThrow()) {
            assertArrayEquals(bundle, in.readAllBytes());
        }
    }

    @Test
    void cachesVerifiesAndServesBinariesReadOnly() throws Exception {
        S3Presigner presigner = mock(S3Presigner.class);
        AwsStorageTypeServiceImpl withPresigner = AwsStorageTypeServiceImpl.builder()
                .s3client(s3Client)
                .s3Presigner(presigner)
                .bucketName(bucketName)
                .storageRetryMetrics(new io.terrakube.api.plugin.storage.StorageRetryMetrics(
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()))
                .build();

        java.nio.file.Path binFile = java.nio.file.Files.createTempFile("tf-bin-", ".tmp");
        try {
            java.nio.file.Files.writeString(binFile, "binary-data");
            withPresigner.saveCachedBinary("terraform", "1.9.5", "linux", "amd64", binFile, "abc123");
            verify(s3Client).putObject(argThat((PutObjectRequest r) ->
                    "tfbinary/terraform/1.9.5/linux_amd64/terraform".equals(r.key())
                            && r.overrideConfiguration().isPresent()
                            && r.overrideConfiguration().get().apiCallTimeout().orElseThrow().getSeconds() >= 60),
                    any(RequestBody.class));
            verify(s3Client).putObject(argThat((PutObjectRequest r) ->
                    "tfbinary/terraform/1.9.5/linux_amd64/terraform.sha256".equals(r.key())), any(RequestBody.class));
        } finally {
            java.nio.file.Files.deleteIfExists(binFile);
        }

        when(s3Client.headObject(argThat((HeadObjectRequest r) -> r != null
                && "tfbinary/terraform/1.9.5/linux_amd64/terraform".equals(r.key()))))
                .thenReturn(HeadObjectResponse.builder().build());
        when(s3Client.headObject(argThat((HeadObjectRequest r) -> r != null
                && "tfbinary/terraform/1.9.5/linux_amd64/terraform.sha256".equals(r.key()))))
                .thenReturn(HeadObjectResponse.builder().build());
        assertTrue(withPresigner.cachedBinaryExists("terraform", "1.9.5", "linux", "amd64"));

        ResponseBytes<GetObjectResponse> sumResp = mock(ResponseBytes.class);
        when(sumResp.asByteArray()).thenReturn("abc123\n".getBytes(StandardCharsets.UTF_8));
        when(s3Client.getObject(argThat((GetObjectRequest r) -> r != null
                && "tfbinary/terraform/1.9.5/linux_amd64/terraform.sha256".equals(r.key())), any(ResponseTransformer.class)))
                .thenReturn(sumResp);
        assertEquals(Optional.of("abc123"), withPresigner.getCachedBinaryChecksum("terraform", "1.9.5", "linux", "amd64"));

        PresignedGetObjectRequest getPresigned = mock(PresignedGetObjectRequest.class);
        when(getPresigned.url()).thenReturn(URI.create("https://s3.example.com/bin?sig=1").toURL());
        when(getPresigned.signedHeaders()).thenReturn(Map.of());
        when(getPresigned.expiration()).thenReturn(Instant.ofEpochSecond(1_800_000_000L));
        when(presigner.presignGetObject(any(GetObjectPresignRequest.class))).thenReturn(getPresigned);
        assertEquals("https://s3.example.com/bin?sig=1",
                withPresigner.generateBinaryDownloadUrl("terraform", "1.9.5", "linux", "amd64", Duration.ofMinutes(15))
                        .orElseThrow().url());
    }

    @Test
    void writesWriteOnceStateHistoryWithoutTouchingLiveStateAndThrowsConflictOnDuplicate() throws Exception {
        java.nio.file.Path stateFile = java.nio.file.Files.createTempFile("aws-state-", ".json");
        try {
            java.nio.file.Files.writeString(stateFile, "{\"version\":4}");
            awsStorageTypeService.saveTerraformStateJsonHistory("org1", "ws1", "hist-1", stateFile, 13L);
            awsStorageTypeService.saveRawStateHistory("org1", "ws1", "hist-1", stateFile, 13L);

            verify(s3Client).putObject(argThat((PutObjectRequest r) ->
                    "tfstate/org1/ws1/state/hist-1.json".equals(r.key())
                            && "*".equals(r.ifNoneMatch())
                            && r.overrideConfiguration().isPresent()), any(RequestBody.class));
            verify(s3Client).putObject(argThat((PutObjectRequest r) ->
                    "tfstate/org1/ws1/state/hist-1.raw.json".equals(r.key())
                            && "*".equals(r.ifNoneMatch())), any(RequestBody.class));
            verify(s3Client, never()).putObject(argThat((PutObjectRequest r) ->
                    r != null && "tfstate/org1/ws1/terraform.tfstate".equals(r.key())), any(RequestBody.class));

            when(s3Client.putObject(argThat((PutObjectRequest r) ->
                    r != null && "tfstate/org1/ws1/state/hist-dup.raw.json".equals(r.key())), any(RequestBody.class)))
                    .thenThrow(S3Exception.builder().statusCode(412).message("Precondition Failed").build());
            assertThrows(io.terrakube.api.plugin.storage.StateHistoryAlreadyExistsException.class,
                    () -> awsStorageTypeService.saveRawStateHistory("org1", "ws1", "hist-dup", stateFile, 13L));
            verify(s3Client, times(1)).putObject(argThat((PutObjectRequest r) ->
                    r != null && "tfstate/org1/ws1/state/hist-dup.raw.json".equals(r.key())), any(RequestBody.class));
        } finally {
            java.nio.file.Files.deleteIfExists(stateFile);
        }
    }
}
