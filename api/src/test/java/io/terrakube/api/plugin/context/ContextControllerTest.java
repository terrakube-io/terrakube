package io.terrakube.api.plugin.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.api.plugin.logs.LogsService;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.streaming.StreamingService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.security.Principal;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContextControllerTest {

    private final Principal executorPrincipal = Mockito.mock(Principal.class);

    private final Principal uiPrincipal = Mockito.mock(Principal.class);

    @SuppressWarnings("unchecked")
    private final RedisTemplate<String, Object> redisTemplate = Mockito.mock(RedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, Object> valueOperations = Mockito.mock(ValueOperations.class);

    {
        InMemoryContextWriteLock.stub(redisTemplate, valueOperations);
    }

    private final io.terrakube.api.plugin.policy.PolicyEvaluationService policyEvaluationService =
            Mockito.mock(io.terrakube.api.plugin.policy.PolicyEvaluationService.class);

    private AuthenticatedUser authenticatedUser() {
        AuthenticatedUser authenticatedUser = Mockito.mock(AuthenticatedUser.class);
        when(authenticatedUser.isServiceAccountInternal(Mockito.any()))
                .thenAnswer(invocation -> invocation.<com.yahoo.elide.core.security.User>getArgument(0).getPrincipal() == executorPrincipal);
        return authenticatedUser;
    }

    private MockMvc mockMvc(ContextController controller) {
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ContextExceptionHandler(new ContextProperties()))
                .build();
    }

    private ContextController controller(StorageTypeService storageTypeService, JobRepository jobRepository) {
        return controller(storageTypeService, jobRepository, new SimpleMeterRegistry());
    }

    private ContextController controller(StorageTypeService storageTypeService, JobRepository jobRepository, MeterRegistry meterRegistry) {
        return controller(storageTypeService, jobRepository, meterRegistry, Mockito.mock(StreamingService.class));
    }

    private ContextController controller(StorageTypeService storageTypeService, JobRepository jobRepository, MeterRegistry meterRegistry,
                                         StreamingService streamingService) {
        return controller(storageTypeService, jobRepository, meterRegistry, streamingService, null);
    }

    private ContextController controller(StorageTypeService storageTypeService, JobRepository jobRepository, MeterRegistry meterRegistry,
                                         StreamingService streamingService,
                                         io.terrakube.api.plugin.security.job.JobLogAccessService jobLogAccessService) {
        ContextProperties properties = new ContextProperties();
        ContextStorageMetrics storageMetrics = new ContextStorageMetrics(meterRegistry);
        ContextReadService readService = new ContextReadService(storageTypeService, storageMetrics, properties, meterRegistry);
        ContextSanitizer sanitizer = new ContextSanitizer(new ObjectMapper());
        ContextWriteService writeService = new ContextWriteService(jobRepository, new ContextWriteLock(redisTemplate), readService,
                sanitizer, storageTypeService, storageMetrics, new ObjectMapper());
        return new ContextController(sanitizer, streamingService, readService, writeService,
                policyEvaluationService, jobLogAccessService, authenticatedUser(), new ObjectMapper(), planSummaryRecorder, logsService);
    }

    // Null unless a test sets it, which is how the controller is built without a recorder.
    private PlanSummaryRecorder planSummaryRecorder;

    private LogsService logsService = Mockito.mock(LogsService.class);

    /** A storage mock whose reads return the last saved context, so successive writes build on each other. */
    private StorageTypeService inMemoryStorage(String initialContext) {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        AtomicReference<String> stored = new AtomicReference<>(initialContext);
        when(storageTypeService.getContext(1)).thenAnswer(invocation -> stored.get());
        when(storageTypeService.saveContext(Mockito.eq(1), Mockito.anyString())).thenAnswer(invocation -> {
            stored.set(invocation.getArgument(1));
            return stored.get();
        });
        return storageTypeService;
    }

    private JobRepository runningJob() {
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        Job job = Mockito.mock(Job.class);
        when(job.getStatus()).thenReturn(JobStatus.running);
        when(jobRepository.findById(1)).thenReturn(Optional.of(job));
        return jobRepository;
    }

    @Test
    void patchMergesOnlyTouchedEntriesUnderTheWriteLock() throws IOException {
        StorageTypeService storageTypeService = inMemoryStorage("{\"planRenderedText\":{\"s1\":\"text\"}}");
        JobRepository jobRepository = runningJob();
        ContextController controller = controller(storageTypeService, jobRepository);

        ResponseEntity<String> response = controller.patchContext(1,
                "{\"revision\":10,\"set\":{\"planStructuredOutput/s1\":[],\"structuredOutputStatus\":{\"state\":\"COMPLETE\"}}}");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("{\"applied\":2,\"skipped\":0}", response.getBody());
        verify(valueOperations).setIfAbsent(Mockito.eq("job-context-write-lock:1"), Mockito.anyString(), Mockito.any(Duration.class));
        verify(redisTemplate).execute(Mockito.any(RedisScript.class), Mockito.eq(List.of("job-context-write-lock:1")), Mockito.anyString());
        verify(storageTypeService).saveContext(1, "{\"planRenderedText\":{\"s1\":\"text\"},"
                + "\"contextRevisions\":{\"planStructuredOutput/s1\":10,\"structuredOutputStatus\":10},"
                + "\"planStructuredOutput\":{\"s1\":[]},\"structuredOutputStatus\":{\"state\":\"COMPLETE\"}}");
    }

    @Test
    void aFinalPlanPatchThatWasAppliedIsRecordedOnceFromTheRawBody() throws IOException {
        planSummaryRecorder = Mockito.mock(PlanSummaryRecorder.class);
        ContextController controller = controller(inMemoryStorage(null), runningJob());
        String body = "{\"revision\":10,\"set\":{\"planStructuredOutput/s1\":[]}}";

        ResponseEntity<String> response = controller.patchContext(1, body);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        org.mockito.ArgumentCaptor<JsonNode> sent = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
        verify(planSummaryRecorder, times(1)).recordFromPatch(Mockito.eq(1), sent.capture());
        assertEquals(new ObjectMapper().readTree(body), sent.getValue());
    }

    @Test
    void aPlanPatchThatWasSkippedAsStaleIsNotRecordedAgain() throws IOException {
        planSummaryRecorder = Mockito.mock(PlanSummaryRecorder.class);
        ContextController controller = controller(
                inMemoryStorage("{\"contextRevisions\":{\"planStructuredOutput/s1\":10},\"planStructuredOutput\":{\"s1\":[]}}"),
                runningJob());

        ResponseEntity<String> response = controller.patchContext(1, "{\"revision\":10,\"set\":{\"planStructuredOutput/s1\":[]}}");

        assertEquals("{\"applied\":0,\"skipped\":1}", response.getBody());
        verify(planSummaryRecorder, never()).recordFromPatch(Mockito.anyInt(), Mockito.any());
    }

    @Test
    void aPatchWithoutAPlanSnapshotIsNotRecorded() throws IOException {
        planSummaryRecorder = Mockito.mock(PlanSummaryRecorder.class);
        ContextController controller = controller(inMemoryStorage(null), runningJob());

        controller.patchContext(1, "{\"revision\":1,\"set\":{\"terrakubeUI/s1\":\"ui\"}}");

        verify(planSummaryRecorder, never()).recordFromPatch(Mockito.anyInt(), Mockito.any());
    }

    @Test
    void aRecorderThatThrowsNeverFailsTheExecutorsWrite() throws IOException {
        planSummaryRecorder = Mockito.mock(PlanSummaryRecorder.class);
        Mockito.doThrow(new IllegalStateException("database down")).when(planSummaryRecorder)
                .recordFromPatch(Mockito.anyInt(), Mockito.any());
        ContextController controller = controller(inMemoryStorage(null), runningJob());

        ResponseEntity<String> response = controller.patchContext(1, "{\"revision\":10,\"set\":{\"planStructuredOutput/s1\":[]}}");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("{\"applied\":1,\"skipped\":0}", response.getBody());
    }

    @Test
    void allStalePatchWritesNothing() throws IOException {
        StorageTypeService storageTypeService = inMemoryStorage("{\"contextRevisions\":{\"terrakubeUI/s1\":10},\"terrakubeUI\":{\"s1\":\"final\"}}");
        ContextController controller = controller(storageTypeService, runningJob());

        ResponseEntity<String> response = controller.patchContext(1, "{\"revision\":10,\"set\":{\"terrakubeUI/s1\":\"progress\"}}");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("{\"applied\":0,\"skipped\":1}", response.getBody());
        verify(storageTypeService, never()).saveContext(Mockito.anyInt(), Mockito.anyString());
    }

    @Test
    void patchRejectsInvalidPayloadsBeforeTakingTheLock() throws Exception {
        StorageTypeService storageTypeService = inMemoryStorage(null);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        MockMvc mvc = mockMvc(controller(storageTypeService, jobRepository));
        long future = (System.currentTimeMillis() + 20_000) * ContextPatchApplier.REVISION_EPOCH_SCALE;
        StringBuilder oversized = new StringBuilder("{\"revision\":1,\"set\":{");
        for (int i = 0; i <= ContextPatchApplier.MAX_ENTRIES; i++) {
            oversized.append(i == 0 ? "" : ",").append("\"terraformOutputs/s").append(i).append("\":[]");
        }
        oversized.append("}}");

        for (String patch : new String[]{
                "{",
                "[]",
                "{\"set\":{\"a\":1}}",
                "{\"revision\":0,\"set\":{\"a\":1}}",
                "{\"revision\":\"5\",\"set\":{\"a\":1}}",
                "{\"revision\":1.5,\"set\":{\"a\":1}}",
                "{\"revision\":" + future + ",\"set\":{\"a\":1}}",
                "{\"revision\":1}",
                "{\"revision\":1,\"set\":{}}",
                "{\"revision\":1,\"set\":[]}",
                oversized.toString(),
                "{\"revision\":1,\"set\":{\"a/b/c\":1}}",
                "{\"revision\":1,\"set\":{\"a/\":1}}",
                "{\"revision\":1,\"set\":{\"/b\":1}}",
                "{\"revision\":1,\"set\":{\"contextRevisions\":{}}}",
                "{\"revision\":1,\"set\":{\"contextRevisions/a\":1}}"}) {
            MvcResult res = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1/patch")
                    .contentType(MediaType.APPLICATION_JSON).content(patch)).andReturn();
            assertEquals(HttpStatus.BAD_REQUEST.value(), res.getResponse().getStatus(), patch);
        }
        Mockito.verifyNoInteractions(jobRepository, storageTypeService, redisTemplate);
    }

    @Test
    void patchForMissingJobReturnsNotFound() throws Exception {
        StorageTypeService storageTypeService = inMemoryStorage(null);
        MockMvc mvc = mockMvc(controller(storageTypeService, mock(JobRepository.class)));

        MvcResult res = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1/patch")
                .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":1,\"set\":{\"a\":1}}")).andReturn();

        assertEquals(HttpStatus.NOT_FOUND.value(), res.getResponse().getStatus());
        verify(storageTypeService, never()).saveContext(Mockito.anyInt(), Mockito.anyString());
    }

    @Test
    void patchForTerminalJobReturnsConflict() throws Exception {
        StorageTypeService storageTypeService = inMemoryStorage(null);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        Job job = Mockito.mock(Job.class);
        when(job.getStatus()).thenReturn(JobStatus.failed);
        when(jobRepository.findById(1)).thenReturn(Optional.of(job));
        MockMvc mvc = mockMvc(controller(storageTypeService, jobRepository));

        MvcResult res = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1/patch")
                .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":1,\"set\":{\"a\":1}}")).andReturn();

        assertEquals(HttpStatus.CONFLICT.value(), res.getResponse().getStatus());
        verify(storageTypeService, never()).saveContext(Mockito.anyInt(), Mockito.anyString());
    }

    @Test
    void writesFailWithoutWritingWhenTheStoredContextCannotBeRead() throws Exception {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        when(storageTypeService.getContext(1)).thenThrow(new RuntimeException("apiCallTimeout"));
        MockMvc mvc = mockMvc(controller(storageTypeService, runningJob()));

        MvcResult patched = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1/patch")
                .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":1,\"set\":{\"a\":1}}")).andReturn();
        MvcResult replaced = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1")
                .contentType(MediaType.APPLICATION_JSON).content("{\"a\":1}")).andReturn();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE.value(), patched.getResponse().getStatus());
        assertEquals("5", patched.getResponse().getHeader("Retry-After"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE.value(), replaced.getResponse().getStatus());
        verify(storageTypeService, never()).saveContext(Mockito.anyInt(), Mockito.anyString());
    }

    @Test
    void patchFailsWithoutWritingWhenTheStoredContextIsMalformed() throws Exception {
        for (String malformed : new String[]{"{\"truncated\":", "[]"}) {
            StorageTypeService storageTypeService = inMemoryStorage(malformed);
            MockMvc mvc = mockMvc(controller(storageTypeService, runningJob()));

            MvcResult response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1/patch")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":1,\"set\":{\"a\":1}}")).andReturn();

            assertEquals(HttpStatus.SERVICE_UNAVAILABLE.value(), response.getResponse().getStatus(), malformed);
            verify(storageTypeService, never()).saveContext(Mockito.anyInt(), Mockito.anyString());
        }
    }

    @Test
    void legacySaveRepairsAMalformedStoredContext() throws IOException {
        StorageTypeService storageTypeService = inMemoryStorage("{\"truncated\":");
        ContextController controller = controller(storageTypeService, runningJob());

        ResponseEntity<String> response = controller.saveContext(1, "{\"a\":1}");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        verify(storageTypeService).saveContext(1, "{\"a\":1}");
    }

    @Test
    void legacySaveRejectsANonObjectBody() throws Exception {
        StorageTypeService storageTypeService = inMemoryStorage(null);
        JobRepository jobRepository = runningJob();
        MockMvc mvc = mockMvc(controller(storageTypeService, jobRepository));

        for (String body : new String[]{"[]", "\"text\"", "1", "null"}) {
            MvcResult res = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1")
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
            assertEquals(HttpStatus.BAD_REQUEST.value(), res.getResponse().getStatus(), body);
        }
        verify(jobRepository, never()).findById(Mockito.anyInt());
        verify(storageTypeService, never()).saveContext(Mockito.anyInt(), Mockito.anyString());
    }

    @Test
    void legacySaveRunsThePolicyHookOnlyWhenPolicyEvaluationChanges() throws IOException {
        StorageTypeService storageTypeService = inMemoryStorage(null);
        ContextController controller = controller(storageTypeService, runningJob());

        controller.saveContext(1, "{\"policyEvaluation\":{\"status\":\"PASSED\"}}");
        // A script writing back what it read, plus its own key.
        controller.saveContext(1, "{\"policyEvaluation\":{\"status\":\"PASSED\"},\"custom\":1}");
        verify(policyEvaluationService, times(1)).processPolicyEvaluationContext(Mockito.eq(1), Mockito.anyString());

        controller.saveContext(1, "{\"policyEvaluation\":{\"status\":\"FAILED\"}}");
        verify(policyEvaluationService, times(2)).processPolicyEvaluationContext(Mockito.eq(1), Mockito.anyString());

        // A patched (revisioned) policyEvaluation cannot be changed by a full replace, so the hook does not re-run.
        controller.patchContext(1, "{\"revision\":1,\"set\":{\"policyEvaluation\":{\"status\":\"PASSED\"}}}");
        controller.saveContext(1, "{\"policyEvaluation\":{\"status\":\"FORGED\"}}");
        verify(policyEvaluationService, times(3)).processPolicyEvaluationContext(Mockito.eq(1), Mockito.anyString());
    }

    @Test
    void writeLockFailureReturnsServiceUnavailableWithRetryAfter() throws Exception {
        StorageTypeService storageTypeService = inMemoryStorage(null);
        Mockito.doThrow(new RedisConnectionFailureException("Redis down"))
                .when(valueOperations).setIfAbsent(Mockito.anyString(), Mockito.any(), Mockito.any(Duration.class));
        MockMvc mvc = mockMvc(controller(storageTypeService, runningJob()));

        MvcResult response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1/patch")
                .contentType(MediaType.APPLICATION_JSON).content("{\"revision\":1,\"set\":{\"a\":1}}")).andReturn();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE.value(), response.getResponse().getStatus());
        assertEquals("5", response.getResponse().getHeader("Retry-After"));
        MvcResult saveRes = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1")
                .contentType(MediaType.APPLICATION_JSON).content("{\"a\":1}")).andReturn();
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE.value(), saveRes.getResponse().getStatus());
        verify(storageTypeService, never()).saveContext(Mockito.anyInt(), Mockito.anyString());
    }

    @Test
    void policyHookRunsOnlyWhenAPatchAppliesPolicyEvaluation() throws IOException {
        StorageTypeService storageTypeService = inMemoryStorage(null);
        ContextController controller = controller(storageTypeService, runningJob());

        controller.patchContext(1, "{\"revision\":1,\"set\":{\"terrakubeUI/s1\":\"ui\"}}");
        verify(policyEvaluationService, never()).processPolicyEvaluationContext(Mockito.anyInt(), Mockito.anyString());

        controller.patchContext(1, "{\"revision\":2,\"set\":{\"policyEvaluation\":{\"status\":\"PASSED\"}}}");
        verify(policyEvaluationService).processPolicyEvaluationContext(Mockito.eq(1),
                Mockito.argThat(context -> context.contains("\"policyEvaluation\"") && context.contains("\"terrakubeUI\"")));

        // A retried (stale) policy patch must not re-run the hook.
        controller.patchContext(1, "{\"revision\":2,\"set\":{\"policyEvaluation\":{\"status\":\"PASSED\"}}}");
        verify(policyEvaluationService, times(1)).processPolicyEvaluationContext(Mockito.anyInt(), Mockito.anyString());
    }

    @Test
    void legacySaveKeepsNewerPatchedEntries() throws IOException {
        StorageTypeService storageTypeService = inMemoryStorage(null);
        ContextController controller = controller(storageTypeService, runningJob());
        controller.patchContext(1, "{\"revision\":7,\"set\":{\"planRenderedText/s1\":\"text\"}}");

        // A script that read the document before the patch writes it back with its own key.
        ResponseEntity<String> response = controller.saveContext(1, "{\"custom\":\"value\"}");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("{\"custom\":\"value\",\"planRenderedText\":{\"s1\":\"text\"},"
                + "\"contextRevisions\":{\"planRenderedText/s1\":7}}", response.getBody());
    }

    @Test
    void rejectsInvalidJsonPayloads() throws Exception {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        MockMvc mvc = mockMvc(controller(storageTypeService, jobRepository));

        MvcResult response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1")
                .contentType(MediaType.APPLICATION_JSON).content("{")).andReturn();

        assertEquals(HttpStatus.BAD_REQUEST.value(), response.getResponse().getStatus());
        verify(storageTypeService, never()).saveContext(Mockito.anyInt(), Mockito.anyString());
    }

    @Test
    void rejectsContextWritesForTerminalFailureJobs() throws Exception {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        Job job = Mockito.mock(Job.class);
        when(job.getStatus()).thenReturn(JobStatus.cancelled);
        when(jobRepository.findById(1)).thenReturn(Optional.of(job));
        MockMvc mvc = mockMvc(controller(storageTypeService, jobRepository));

        MvcResult response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1")
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();

        assertEquals(HttpStatus.CONFLICT.value(), response.getResponse().getStatus());
        verify(storageTypeService, never()).saveContext(Mockito.anyInt(), Mockito.anyString());
    }

    @Test
    void savesContextForQueuedJobs() throws IOException {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        Job job = Mockito.mock(Job.class);
        when(job.getStatus()).thenReturn(JobStatus.queue);
        when(jobRepository.findById(1)).thenReturn(Optional.of(job));
        when(storageTypeService.saveContext(1, "{\"planStructuredOutput\":{}}"))
                .thenReturn("{\"planStructuredOutput\":{}}");
        ContextController controller = controller(storageTypeService, jobRepository);

        ResponseEntity<String> response = controller.saveContext(1, "{\"planStructuredOutput\":{}}");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("{\"planStructuredOutput\":{}}", response.getBody());
    }

    @Test
    void savesContextForCompletedJobs() throws IOException {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        Job job = Mockito.mock(Job.class);
        when(job.getStatus()).thenReturn(JobStatus.completed);
        when(jobRepository.findById(1)).thenReturn(Optional.of(job));
        when(storageTypeService.saveContext(1, "{\"planStructuredOutput\":{}}"))
                .thenReturn("{\"planStructuredOutput\":{}}");
        ContextController controller = controller(storageTypeService, jobRepository);

        ResponseEntity<String> response = controller.saveContext(1, "{\"planStructuredOutput\":{}}");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("{\"planStructuredOutput\":{}}", response.getBody());
    }

    @Test
    void redactsSensitiveValuesWhenReadingContext() throws IOException {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        when(storageTypeService.getContext(22)).thenReturn("""
                {
                  "planStructuredOutput": {
                    "step-1": [
                      {
                        "before": {
                          "variables": [
                            {
                              "name": "CONSUMER_COUNT",
                              "value": "0"
                            }
                          ]
                        },
                        "beforeSensitive": {
                          "variables": [
                            {
                              "value": true
                            }
                          ]
                        },
                        "after": {
                          "variables": [
                            {
                              "name": "CONSUMER_COUNT",
                              "value": "2"
                            }
                          ]
                        },
                        "afterSensitive": {
                          "variables": [
                            {
                              "value": true
                            }
                          ]
                        }
                      }
                    ]
                  }
                }
                """);
        ContextController controller = controller(storageTypeService, jobRepository);

        ResponseEntity<String> response = controller.getContext(22, uiPrincipal);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertFalse(response.getBody().contains("\"value\":\"0\""));
        assertFalse(response.getBody().contains("\"value\":\"2\""));
        assertTrue(response.getBody().contains("\"name\":\"CONSUMER_COUNT\""));
        assertTrue(response.getBody().contains("\"value\":null"));
    }

    @Test
    void redactsSensitiveValuesBeforeSavingContext() throws IOException {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        Job job = Mockito.mock(Job.class);
        when(job.getStatus()).thenReturn(JobStatus.queue);
        when(jobRepository.findById(1)).thenReturn(Optional.of(job));
        when(storageTypeService.saveContext(Mockito.eq(1), Mockito.anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        ContextController controller = controller(storageTypeService, jobRepository);

        ResponseEntity<String> response = controller.saveContext(1, """
                {
                  "planStructuredOutput": {
                    "step-1": [
                      {
                        "before": {
                          "variables": [
                            {
                              "name": "CONSUMER_COUNT",
                              "value": "0"
                            }
                          ]
                        },
                        "beforeSensitive": {
                          "variables": [
                            {
                              "value": true
                            }
                          ]
                        }
                      }
                    ]
                  }
                }
                """);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertFalse(response.getBody().contains("\"value\":\"0\""));
        verify(storageTypeService).saveContext(Mockito.eq(1), Mockito.argThat(savedContext -> !savedContext.contains("\"value\":\"0\"")));
    }

    @Test
    void redactsSensitiveValuesFromApplyStructuredOutput() throws IOException {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        Job job = Mockito.mock(Job.class);
        when(job.getStatus()).thenReturn(JobStatus.running);
        when(jobRepository.findById(1)).thenReturn(Optional.of(job));
        when(storageTypeService.saveContext(Mockito.eq(1), Mockito.anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        ContextController controller = controller(storageTypeService, jobRepository);

        ResponseEntity<String> response = controller.saveContext(1, """
                {
                  "applyStructuredOutput": {
                    "step-1": [
                      {
                        "address": "aws_instance.example",
                        "before": {"password": "old-secret"},
                        "beforeSensitive": {"password": true},
                        "after": {"password": "new-secret"},
                        "afterSensitive": {"password": true},
                        "status": "applied"
                      }
                    ]
                  }
                }
                """);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertFalse(response.getBody().contains("old-secret"));
        assertFalse(response.getBody().contains("new-secret"));
        assertTrue(response.getBody().contains("\"status\":\"applied\""));
    }

    @Test
    void redactsSensitiveValuesFromTerraformOutputs() throws IOException {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        Job job = Mockito.mock(Job.class);
        when(job.getStatus()).thenReturn(JobStatus.running);
        when(jobRepository.findById(1)).thenReturn(Optional.of(job));
        when(storageTypeService.saveContext(Mockito.eq(1), Mockito.anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        ContextController controller = controller(storageTypeService, jobRepository);

        ResponseEntity<String> response = controller.saveContext(1, """
                {
                  "terraformOutputs": {
                    "step-1": [
                      {"name": "random_value", "value": "sad-otter", "sensitive": false},
                      {"name": "random_password_result", "value": "top-secret", "sensitive": true}
                    ]
                  }
                }
                """);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertFalse(response.getBody().contains("top-secret"));
        assertTrue(response.getBody().contains("\"value\":\"sad-otter\""));
        assertTrue(response.getBody().contains("\"name\":\"random_password_result\""));
    }

    @Test
    void storageReadFailureReturnsServiceUnavailableNotFiveHundred() throws Exception {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        when(storageTypeService.getContext(9)).thenThrow(new RuntimeException("apiCallTimeout"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MockMvc mvc = mockMvc(controller(storageTypeService, jobRepository, registry));

        MvcResult response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/context/v1/9")
                .principal(uiPrincipal)).andReturn();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE.value(), response.getResponse().getStatus());
        assertTrue(response.getResponse().getContentAsString().contains("\"state\":\"UNAVAILABLE\""));
        assertEquals("5", response.getResponse().getHeader("Retry-After"));
        assertEquals(1.0, registry.get("terrakube.api.context.storage.failures")
                .tag("operation", "read").counter().count());
    }

    @Test
    void missingContextReturnsPendingNotEmptyPlan() throws IOException {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        when(storageTypeService.getContext(4)).thenReturn(null);
        ContextController controller = controller(storageTypeService, jobRepository);

        ResponseEntity<String> response = controller.getContext(4, uiPrincipal);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertTrue(response.getBody().contains("\"state\":\"PENDING\""));
    }

    @Test
    void getContextHttpStreamsTheSameBodyAndStatusAsTheDirectRead() throws Exception {
        // getContext(int, Principal) stays a plain in-process method for the unit tests above; the
        // real HTTP GET is now served by getContextHttp, which wraps that same result in a
        // StreamingResponseBody so the embedded server never commits a Content-Length (see
        // docs/ops/api-response-compression.md). This test proves that wrapping doesn't change
        // what a real client over HTTP actually receives.
        //
        // A StreamingResponseBody is written asynchronously by Spring MVC, so the first perform()
        // only gets as far as starting that async dispatch - the body isn't written yet. The second
        // perform(asyncDispatch(...)) drives it to completion before the response is read.
        StorageTypeService storageTypeService = inMemoryStorage("{\"planRenderedText\":{\"s1\":\"text\"}}");
        MockMvc mvc = mockMvc(controller(storageTypeService, Mockito.mock(JobRepository.class)));

        MvcResult started = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/context/v1/1")
                .principal(uiPrincipal)).andReturn();
        MvcResult response = started.getRequest().isAsyncStarted()
                ? mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(started)).andReturn()
                : started;

        assertEquals(HttpStatus.OK.value(), response.getResponse().getStatus());
        assertEquals("{\"planRenderedText\":{\"s1\":\"text\"}}", response.getResponse().getContentAsString());
    }

    @Test
    void getContextHttpReturnsNotFoundForAMissingJobWithNoBody() throws Exception {
        io.terrakube.api.plugin.security.job.JobLogAccessService accessService =
                Mockito.mock(io.terrakube.api.plugin.security.job.JobLogAccessService.class);
        when(accessService.checkJobAccess(Mockito.any(), Mockito.eq(99)))
                .thenReturn(io.terrakube.api.plugin.security.job.JobLogAccessService.LogAccessResult.NOT_FOUND);
        MockMvc mvc = mockMvc(controller(inMemoryStorage(null), Mockito.mock(JobRepository.class),
                new SimpleMeterRegistry(), Mockito.mock(StreamingService.class), accessService));

        MvcResult response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/context/v1/99")
                .principal(uiPrincipal)).andReturn();

        assertEquals(HttpStatus.NOT_FOUND.value(), response.getResponse().getStatus());
        assertEquals("", response.getResponse().getContentAsString());
    }

    @Test
    void successfulWriteRefreshesTheReadCache() throws IOException {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        Job job = Mockito.mock(Job.class);
        when(job.getStatus()).thenReturn(JobStatus.running);
        when(jobRepository.findById(1)).thenReturn(Optional.of(job));
        when(storageTypeService.saveContext(Mockito.eq(1), Mockito.anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        ContextController controller = controller(storageTypeService, jobRepository);

        controller.saveContext(1, "{\"planStructuredOutput\":{\"step-1\":[]}}");
        ResponseEntity<String> read = controller.getContext(1, uiPrincipal);

        assertEquals(HttpStatus.OK, read.getStatusCode());
        assertTrue(read.getBody().contains("\"planStructuredOutput\""));
        // Only the write's own locked fresh read touched storage; the UI read is served from the cache.
        verify(storageTypeService, times(1)).getContext(1);
    }

    @Test
    void executorReadBypassesStaleCacheAndReturnsStorageValue() throws IOException {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        Job job = Mockito.mock(Job.class);
        when(job.getStatus()).thenReturn(JobStatus.running);
        when(jobRepository.findById(1)).thenReturn(Optional.of(job));
        when(storageTypeService.saveContext(Mockito.eq(1), Mockito.anyString()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        ContextController controller = controller(storageTypeService, jobRepository);
        // This pod caches the "stale" write; a newer snapshot then lands in storage via another replica.
        controller.saveContext(1, "{\"planStructuredOutput\":{\"stale\":[]}}");
        when(storageTypeService.getContext(1)).thenReturn("{\"planStructuredOutput\":{\"fresh\":[]}}");

        ResponseEntity<String> read = controller.getContext(1, executorPrincipal);

        assertEquals(HttpStatus.OK, read.getStatusCode());
        assertTrue(read.getBody().contains("\"fresh\""));
        // One read by the write itself, one by the executor.
        verify(storageTypeService, times(2)).getContext(1);
        // The stale cache entry is dropped, so the next UI read goes back to storage.
        assertTrue(controller.getContext(1, uiPrincipal).getBody().contains("\"fresh\""));
        verify(storageTypeService, times(3)).getContext(1);
    }

    @Test
    void uiReadIsServedFromCache() throws IOException {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        when(storageTypeService.getContext(1)).thenReturn("{\"planStructuredOutput\":{}}");
        ContextController controller = controller(storageTypeService, jobRepository);

        controller.getContext(1, uiPrincipal);
        ResponseEntity<String> read = controller.getContext(1, uiPrincipal);

        assertEquals(HttpStatus.OK, read.getStatusCode());
        verify(storageTypeService, times(1)).getContext(1);
    }

    @Test
    void storageWriteFailureReturnsServiceUnavailableNotFiveHundred() throws Exception {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        Job job = Mockito.mock(Job.class);
        when(job.getStatus()).thenReturn(JobStatus.running);
        when(jobRepository.findById(1)).thenReturn(Optional.of(job));
        when(storageTypeService.saveContext(Mockito.eq(1), Mockito.anyString()))
                .thenThrow(new RuntimeException("S3 unavailable"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MockMvc mvc = mockMvc(controller(storageTypeService, jobRepository, registry));

        MvcResult response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1")
                .contentType(MediaType.APPLICATION_JSON).content("{\"planStructuredOutput\":{}}")).andReturn();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE.value(), response.getResponse().getStatus());
        assertEquals(1.0, registry.get("terrakube.api.context.storage.failures")
                .tag("operation", "write").counter().count());
    }

    @Test
    void streamEndpointDelegatesToStreamingServiceWithJobId() {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        StreamingService streamingService = Mockito.mock(StreamingService.class);
        ContextController controller = controller(storageTypeService, jobRepository, new SimpleMeterRegistry(), streamingService);

        controller.streamContext("42", null);

        verify(streamingService).streamJobContextAsync(Mockito.eq("42"), Mockito.any(), Mockito.eq(RecordId.of("0-0")), Mockito.any());
    }

    @Test
    void streamEndpointTreatsWildcardLastEventIdAsStart() {
        StorageTypeService storageTypeService = Mockito.mock(StorageTypeService.class);
        JobRepository jobRepository = Mockito.mock(JobRepository.class);
        StreamingService streamingService = Mockito.mock(StreamingService.class);
        ContextController controller = controller(storageTypeService, jobRepository, new SimpleMeterRegistry(), streamingService);

        controller.streamContext("42", "*");

        verify(streamingService).streamJobContextAsync(Mockito.eq("42"), Mockito.any(), Mockito.eq(RecordId.of("0-0")), Mockito.any());
    }

    @Test
    void runnerTokenCannotPatchOrForgeStepScopedInfracostWhileExecutorAndLegacyWork() throws IOException {
        StorageTypeService storageTypeService = inMemoryStorage(null);
        JobRepository jobRepository = runningJob();
        io.terrakube.api.plugin.security.job.JobLogAccessService accessService =
                Mockito.mock(io.terrakube.api.plugin.security.job.JobLogAccessService.class);
        org.springframework.security.core.Authentication runnerAuth =
                Mockito.mock(org.springframework.security.core.Authentication.class);
        org.springframework.security.core.Authentication execAuth =
                Mockito.mock(org.springframework.security.core.Authentication.class);
        when(accessService.canWriteContext(Mockito.any(), Mockito.eq(1))).thenReturn(true);
        when(accessService.isRunner(runnerAuth)).thenReturn(true);
        when(accessService.isRunner(execAuth)).thenReturn(false);

        ContextController controller = controller(storageTypeService, jobRepository,
                new SimpleMeterRegistry(), Mockito.mock(StreamingService.class), accessService);

        // Executor writes step-scoped infracostSteps/<stepId> via PATCH -> allowed
        ResponseEntity<String> execPatch = controller.patchContext(1,
                "{\"revision\":10,\"set\":{\"infracostSteps/step-1\":{\"status\":\"SUCCESS\",\"totalMonthlyCost\":150.00}}}",
                execAuth);
        assertEquals(HttpStatus.OK, execPatch.getStatusCode());

        // Runner attempts to overwrite step-scoped infracostSteps/<stepId> via PATCH -> 403 Forbidden
        ResponseEntity<String> runnerPatchStep = controller.patchContext(1,
                "{\"revision\":20,\"set\":{\"infracostSteps/step-1\":{\"status\":\"SUCCESS\",\"totalMonthlyCost\":0.00}}}",
                runnerAuth);
        assertEquals(HttpStatus.FORBIDDEN, runnerPatchStep.getStatusCode());

        // Runner attempts to delete or overwrite bare infracostSteps via PATCH -> 403 Forbidden
        ResponseEntity<String> runnerPatchBareNull = controller.patchContext(1,
                "{\"revision\":21,\"set\":{\"infracostSteps\":null}}",
                runnerAuth);
        assertEquals(HttpStatus.FORBIDDEN, runnerPatchBareNull.getStatusCode());
        ResponseEntity<String> runnerPatchBareObj = controller.patchContext(1,
                "{\"revision\":22,\"set\":{\"infracostSteps\":{\"step-1\":{\"status\":\"SUCCESS\",\"totalMonthlyCost\":0.00}}}}",
                runnerAuth);
        assertEquals(HttpStatus.FORBIDDEN, runnerPatchBareObj.getStatusCode());

        // Runner attempts full-document POST forging nested AND flat infracostSteps/<stepId> -> stripped/preserved
        ResponseEntity<String> runnerPost = controller.saveContext(1, """
                {
                  "custom": "ok",
                  "infracostSteps/step-3": {"status": "SUCCESS", "totalMonthlyCost": 0.00},
                  "infracostSteps": {
                    "step-1": {"status": "SUCCESS", "totalMonthlyCost": 0.00},
                    "step-2": {"status": "SUCCESS", "totalMonthlyCost": 0.00}
                  }
                }
                """, runnerAuth);
        assertEquals(HttpStatus.OK, runnerPost.getStatusCode());
        JsonNode afterRunnerPost = new ObjectMapper().readTree(runnerPost.getBody());
        assertEquals("ok", afterRunnerPost.path("custom").asText());
        assertFalse(afterRunnerPost.has("infracostSteps/step-3"));
        assertFalse(afterRunnerPost.path("infracostSteps").has("step-2"));
        assertEquals(150.0, afterRunnerPost.path("infracostSteps").path("step-1").path("totalMonthlyCost").asDouble());

        // Runner writes legacy top-level infracost (Groovy template Context.saveFile) -> allowed, leaving infracostSteps isolated
        ResponseEntity<String> runnerLegacy = controller.saveContext(1, """
                {
                  "infracost": {
                    "version": "0.2",
                    "currency": "USD",
                    "totalMonthlyCost": "88.00",
                    "summary": {"totalDetectedResources": 1}
                  }
                }
                """, runnerAuth);
        assertEquals(HttpStatus.OK, runnerLegacy.getStatusCode());
        JsonNode afterLegacy = new ObjectMapper().readTree(runnerLegacy.getBody());
        assertEquals("88.00", afterLegacy.path("infracost").path("totalMonthlyCost").asText());
        assertEquals(150.0, afterLegacy.path("infracostSteps").path("step-1").path("totalMonthlyCost").asDouble());

        // Runner patching bare legacy "infracost" to null succeeds without affecting "infracostSteps"
        ResponseEntity<String> runnerPatchLegacyNull = controller.patchContext(1,
                "{\"revision\":23,\"set\":{\"infracost\":null}}",
                runnerAuth);
        assertEquals(HttpStatus.OK, runnerPatchLegacyNull.getStatusCode());
        ResponseEntity<String> afterPatchLegacyNull = controller.getContext(1, execAuth);
        JsonNode afterLegacyNullJson = new ObjectMapper().readTree(afterPatchLegacyNull.getBody());
        assertFalse(afterLegacyNullJson.has("infracost"));
        assertEquals(150.0, afterLegacyNullJson.path("infracostSteps").path("step-1").path("totalMonthlyCost").asDouble());
    }

    @Test
    void patchPublishesLiveContextUpdateWhenStructuredOutputIsApplied() throws IOException {
        StorageTypeService storageTypeService = inMemoryStorage("{}");
        JobRepository jobRepository = runningJob();
        logsService = Mockito.mock(LogsService.class);
        ContextController controller = controller(storageTypeService, jobRepository);

        ResponseEntity<String> response = controller.patchContext(1,
                "{\"revision\":10,\"set\":{\"planStructuredOutput/s1\":[{\"address\":\"null_resource.a\"}],\"jobDiagnostics/s1\":[]}}");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        verify(logsService).publishContextUpdate(Mockito.eq(1), Mockito.eq("s1"),
                Mockito.argThat(json -> json.contains("\"phase\":\"plan\"")
                        && json.contains("\"null_resource.a\"")
                        && json.contains("\"jobDiagnostics\"")));
    }

    @Test
    void patchSucceedsEvenWhenLiveContextPublicationFails() throws IOException {
        StorageTypeService storageTypeService = inMemoryStorage("{}");
        JobRepository jobRepository = runningJob();
        logsService = Mockito.mock(LogsService.class);
        Mockito.doThrow(new RuntimeException("redis down"))
                .when(logsService).publishContextUpdate(Mockito.anyInt(), Mockito.anyString(), Mockito.anyString());
        ContextController controller = controller(storageTypeService, jobRepository);

        ResponseEntity<String> response = controller.patchContext(1,
                "{\"revision\":10,\"set\":{\"applyStructuredOutput/s1\":[]}}");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("{\"applied\":1,\"skipped\":0}", response.getBody());
    }

    @Test
    void patchSanitizesSensitiveValuesInPublishedLiveContextUpdateAndPreservesExistingChangesOnDiagnosticsPatch()
            throws IOException {
        StorageTypeService storageTypeService = inMemoryStorage("{}");
        JobRepository jobRepository = runningJob();
        logsService = Mockito.mock(LogsService.class);
        ContextController controller = controller(storageTypeService, jobRepository);

        controller.patchContext(1,
                "{\"revision\":10,\"set\":{\"planStructuredOutput/s1\":[{\"address\":\"aws_db.main\","
                        + "\"after\":{\"password\":\"super-secret\"},\"afterSensitive\":{\"password\":true}}]}}");

        verify(logsService).publishContextUpdate(Mockito.eq(1), Mockito.eq("s1"),
                Mockito.argThat(json -> !json.contains("super-secret")
                        && json.contains("\"password\":null")
                        && json.contains("\"phase\":\"plan\"")));

        Mockito.reset(logsService);
        controller.patchContext(1,
                "{\"revision\":11,\"set\":{\"jobDiagnostics/s1\":[{\"severity\":\"warning\",\"summary\":\"warn\"}]}}");

        verify(logsService).publishContextUpdate(Mockito.eq(1), Mockito.eq("s1"),
                Mockito.argThat(json -> json.contains("aws_db.main")
                        && !json.contains("super-secret")
                        && json.contains("\"summary\":\"warn\"")));
    }

    @Test
    void aRequestSpringMvcRefusesIsNotAnsweredAsARetryable503() throws Exception {
        StorageTypeService storageTypeService = inMemoryStorage(null);
        MockMvc mvc = mockMvc(controller(storageTypeService, mock(JobRepository.class)));

        // A job id that is not a number.
        MvcResult notANumber = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/context/v1/abc"))
                .andReturn();
        assertEquals(HttpStatus.BAD_REQUEST.value(), notANumber.getResponse().getStatus());
        assertNull(notANumber.getResponse().getHeader("Retry-After"));

        // No body.
        MvcResult noBody = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/context/v1/1")
                .contentType(MediaType.APPLICATION_JSON)).andReturn();
        assertEquals(HttpStatus.BAD_REQUEST.value(), noBody.getResponse().getStatus());
        Mockito.verifyNoInteractions(storageTypeService);
    }

    @Test
    void aRefusedAccessIsLeftToSpringSecurity() {
        ContextExceptionHandler handler = new ContextExceptionHandler(new ContextProperties());
        org.springframework.security.access.AccessDeniedException denied =
                new org.springframework.security.access.AccessDeniedException("denied");

        assertSame(denied, assertThrows(org.springframework.security.access.AccessDeniedException.class,
                () -> handler.handleUnavailable(denied)));
    }
}
