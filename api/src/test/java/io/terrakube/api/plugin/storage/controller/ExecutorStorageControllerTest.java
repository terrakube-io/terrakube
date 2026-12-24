package io.terrakube.api.plugin.storage.controller;

import io.terrakube.api.plugin.security.state.StateService;
import io.terrakube.api.plugin.security.token.ExecutorServiceScope;
import io.terrakube.api.plugin.storage.PayloadTooLargeException;
import io.terrakube.api.plugin.storage.StateHistoryAlreadyExistsException;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.model.PresignedUrl;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class ExecutorStorageControllerTest {

    @Mock
    private StorageTypeService storageTypeService;

    @Mock
    private JobRepository jobRepository;

    private ExecutorStorageController controller;
    private MockMvc mockMvc;

    private UUID orgId;
    private UUID wsId;
    private UUID planStepId;
    private UUID applyStepId;
    private int jobId;

    @BeforeEach
    void setUp() {
        orgId = UUID.randomUUID();
        wsId = UUID.randomUUID();
        planStepId = UUID.randomUUID();
        applyStepId = UUID.randomUUID();
        jobId = 42;

        ExecutorServiceScope scope = new ExecutorServiceScope(jobRepository);
        controller = new ExecutorStorageController(
                storageTypeService, scope, 1024L, 512L, 512L, 900L);
        var steps = mock(io.terrakube.api.repository.StepRepository.class);
        controller.setStepRepository(steps);
        org.mockito.Mockito.lenient().when(steps.findById(any(UUID.class))).thenAnswer(inv -> {
            var step = new io.terrakube.api.rs.job.step.Step();
            step.setId(inv.getArgument(0));
            step.setJob(jobRepository.findById(jobId).orElseThrow());
            step.setStatus(JobStatus.running);
            return Optional.of(step);
        });
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new StorageExceptionHandler())
                .build();
    }

    private Job mockBoundJob() {
        Organization org = new Organization();
        org.setId(orgId);
        Workspace ws = new Workspace();
        ws.setId(wsId);
        Job job = new Job();
        job.setId(jobId);
        job.setStatus(JobStatus.running);
        job.setOrganization(org);
        job.setWorkspace(ws);
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        return job;
    }

    private JwtAuthenticationToken executorServiceAuth(UUID stepId) {
        return jwtAuth(Map.of(
                "iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (EXECUTOR)",
                "organizationId", orgId.toString(),
                "jobId", String.valueOf(jobId),
                "stepId", stepId.toString()));
    }

    private static JwtAuthenticationToken jwtAuth(Map<String, Object> claims) {
        Jwt jwt = Jwt.withTokenValue("token-value")
                .header("alg", "HS256")
                .claims(c -> c.putAll(claims))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
        return new JwtAuthenticationToken(jwt);
    }

    @Test
    void uploadAndDownloadPlanAndPlanJsonAllowSameJobApplyStepRead() throws Exception {
        mockBoundJob();
        byte[] planBytes = "binary-plan".getBytes(StandardCharsets.UTF_8);
        byte[] jsonBytes = "{\"format_version\":\"1.2\"}".getBytes(StandardCharsets.UTF_8);

        doAnswer(inv -> {
            InputStream in = inv.getArgument(4);
            assertArrayEquals(planBytes, in.readAllBytes());
            return null;
        }).when(storageTypeService).saveTerraformPlan(eq(orgId.toString()), eq(wsId.toString()),
                eq("42"), eq(planStepId.toString()), any(InputStream.class), anyLong());

        doAnswer(inv -> {
            InputStream in = inv.getArgument(4);
            assertArrayEquals(jsonBytes, in.readAllBytes());
            return null;
        }).when(storageTypeService).saveTerraformPlanJson(eq(orgId.toString()), eq(wsId.toString()),
                eq("42"), eq(planStepId.toString()), any(InputStream.class), anyLong());

        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan",
                        orgId, wsId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId))
                        .content(planBytes))
                .andExpect(status().isNoContent());

        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan-json",
                        orgId, wsId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId))
                        .content(jsonBytes))
                .andExpect(status().isNoContent());

        when(storageTypeService.openPlan(orgId.toString(), wsId.toString(), "42", planStepId.toString(), false))
                .thenReturn(Optional.of(new java.io.ByteArrayInputStream(planBytes)));
        when(storageTypeService.openPlan(orgId.toString(), wsId.toString(), "42", planStepId.toString(), true))
                .thenReturn(Optional.of(new java.io.ByteArrayInputStream(jsonBytes)));

        // Apply step (different stepId in token, same job) can read plan & plan-json from plan step
        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan",
                        orgId, wsId, jobId, planStepId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().bytes(planBytes));

        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan-json",
                        orgId, wsId, jobId, planStepId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().bytes(jsonBytes));
    }

    @Test
    void directPlanUrlIsCappedAndStreamingNeverSigns() throws Exception {
        mockBoundJob();
        String route = "/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan";
        when(storageTypeService.openPlan(orgId.toString(), wsId.toString(), "42", planStepId.toString(), false))
                .thenReturn(Optional.of(new ByteArrayInputStream(new byte[]{42})));
        mockMvc.perform(get(route, orgId, wsId, jobId, planStepId).principal(executorServiceAuth(applyStepId))
                        .header("X-Terrakube-Delivery", "stream"))
                .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().bytes(new byte[]{42}));
        verify(storageTypeService, never()).signPlan(any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any());
        when(storageTypeService.signPlan(eq(orgId.toString()), eq(wsId.toString()), eq("42"), eq(planStepId.toString()),
                eq(false), org.mockito.ArgumentMatchers.argThat((Duration ttl) -> ttl.toSeconds() <= 300)))
                .thenReturn(Optional.of(new PresignedUrl("https://storage.example/read", "GET", Map.of(), Instant.now().plusSeconds(300))));
        mockMvc.perform(get(route, orgId, wsId, jobId, planStepId).principal(executorServiceAuth(applyStepId))
                        .header("X-Terrakube-Delivery", "direct"))
                .andExpect(status().isTemporaryRedirect());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void directDeliveryStreamsWhenSigningIsUnavailable(boolean json) throws Exception {
        mockBoundJob();
        String kind = json ? "plan-json" : "plan";
        byte[] bytes = json ? "{}".getBytes(StandardCharsets.UTF_8) : new byte[]{0, 42, -1};
        when(storageTypeService.signPlan(eq(orgId.toString()), eq(wsId.toString()), eq("42"),
                eq(planStepId.toString()), eq(json), any(Duration.class))).thenReturn(Optional.empty());
        when(storageTypeService.openPlan(orgId.toString(), wsId.toString(), "42", planStepId.toString(), json))
                .thenReturn(Optional.of(new ByteArrayInputStream(bytes)));

        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/{kind}",
                        orgId, wsId, jobId, planStepId, kind).principal(executorServiceAuth(applyStepId))
                        .header("X-Terrakube-Delivery", "direct"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().contentTypeCompatibleWith(json ? MediaType.APPLICATION_JSON : MediaType.APPLICATION_OCTET_STREAM))
                .andExpect(content().bytes(bytes));
    }

    @Test
    void signingFallbackRespectsCapacityAndReleasesPermitOnOversizedPlan() throws Exception {
        mockBoundJob();
        String route = "/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan";
        var streams = (java.util.concurrent.Semaphore) org.springframework.test.util.ReflectionTestUtils
                .getField(controller, "planStreams");
        int permits = streams.drainPermits();
        mockMvc.perform(get(route, orgId, wsId, jobId, planStepId).principal(executorServiceAuth(applyStepId))
                        .header("X-Terrakube-Delivery", "direct"))
                .andExpect(status().isTooManyRequests());
        verify(storageTypeService, never()).openPlan(any(), any(), any(), any(), anyBoolean());
        streams.release(permits);
        when(storageTypeService.openPlan(orgId.toString(), wsId.toString(), "42", planStepId.toString(), false))
                .thenReturn(Optional.of(new ByteArrayInputStream(new byte[513])));
        mockMvc.perform(get(route, orgId, wsId, jobId, planStepId).principal(executorServiceAuth(applyStepId))
                        .header("X-Terrakube-Delivery", "direct"))
                .andExpect(status().is(413));
        assertEquals(permits, streams.availablePermits());
    }

    @Test
    void returns404WhenPlanOrPlanJsonMissing() throws Exception {
        mockBoundJob();
        when(storageTypeService.openPlan(orgId.toString(), wsId.toString(), "42", planStepId.toString(), false))
                .thenReturn(Optional.empty());
        when(storageTypeService.openPlan(orgId.toString(), wsId.toString(), "42", planStepId.toString(), true))
                .thenReturn(Optional.empty());

        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan",
                        orgId, wsId, jobId, planStepId)
                        .principal(executorServiceAuth(applyStepId)).header("X-Terrakube-Delivery", "direct"))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan-json",
                        orgId, wsId, jobId, planStepId)
                        .principal(executorServiceAuth(applyStepId)).header("X-Terrakube-Delivery", "direct"))
                .andExpect(status().isNotFound());
    }

    @Test
    void stepOutputAndOutputPartsUploadAndDelete() throws Exception {
        mockBoundJob();
        byte[] outputBytes = "line 1\nline 2\n".getBytes(StandardCharsets.UTF_8);
        byte[] partBytes = "part 1\n".getBytes(StandardCharsets.UTF_8);

        doAnswer(inv -> {
            assertArrayEquals(outputBytes, ((InputStream) inv.getArgument(3)).readAllBytes());
            return null;
        }).when(storageTypeService).saveStepOutput(eq(orgId.toString()), eq("42"), eq(planStepId.toString()),
                any(InputStream.class), anyLong());

        doAnswer(inv -> {
            assertArrayEquals(partBytes, ((InputStream) inv.getArgument(4)).readAllBytes());
            return null;
        }).when(storageTypeService).saveStepOutputPart(eq(orgId.toString()), eq("42"), eq(planStepId.toString()),
                eq(3), any(InputStream.class), anyLong());

        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/job/{job}/step/{step}/output",
                        orgId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId))
                        .content(outputBytes))
                .andExpect(status().isNoContent());

        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/job/{job}/step/{step}/output-parts/3",
                        orgId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId))
                        .content(partBytes))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/api/v1/internal/storage/organization/{org}/job/{job}/step/{step}/output-parts/3",
                        orgId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId)))
                .andExpect(status().isNoContent());
        verify(storageTypeService).deleteStepOutputPart(orgId.toString(), "42", planStepId.toString(), 3);

        mockMvc.perform(delete("/api/v1/internal/storage/organization/{org}/job/{job}/step/{step}/output-parts",
                        orgId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId)))
                .andExpect(status().isNoContent());
        verify(storageTypeService).deleteStepOutputParts(orgId.toString(), "42", planStepId.toString());
    }

    @Test
    void artifactPresignedUrlsAndStreamingFallbackAndDelete() throws Exception {
        Job boundJob = mockBoundJob();
        boundJob.setTerraformPlanArtifacts("https://api.example/api/v1/internal/storage/plan-artifacts/"
                + orgId + "/" + wsId + "/" + jobId + "/" + planStepId + "/plan-artifacts.tar.gz");
        Instant expires = Instant.ofEpochSecond(1_800_000_000L);
        when(storageTypeService.generateArtifactDownloadUrl(eq(orgId.toString()), eq(wsId.toString()), eq(jobId),
                eq(planStepId.toString()), eq(Duration.ofSeconds(900))))
                .thenReturn(Optional.empty());

        String expectedFallback = "/api/v1/internal/storage/organization/" + orgId + "/workspace/" + wsId + "/job/42/artifacts/content";

        mockMvc.perform(post("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/artifacts/upload-url",
                        orgId, wsId, jobId)
                        .principal(executorServiceAuth(planStepId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").doesNotExist())
                .andExpect(jsonPath("$.fallbackApiPath").value(expectedFallback));

        // forceStreaming=true skips presigned URL generation
        mockMvc.perform(post("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/artifacts/upload-url",
                        orgId, wsId, jobId)
                        .param("forceStreaming", "true")
                        .principal(executorServiceAuth(planStepId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").doesNotExist())
                .andExpect(jsonPath("$.fallbackApiPath").value(expectedFallback));
        verify(storageTypeService, never()).generateArtifactUploadUrl(anyString(), anyString(), anyInt(), anyString(), any());

        // Download URL fallback when backend returns empty
        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/artifacts/download-url",
                        orgId, wsId, jobId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").doesNotExist())
                .andExpect(jsonPath("$.fallbackApiPath").value(expectedFallback));

        // Streaming upload & download & delete
        byte[] bundle = "gzip-bundle-bytes".getBytes(StandardCharsets.UTF_8);
        doAnswer(inv -> {
            assertArrayEquals(bundle, ((InputStream) inv.getArgument(4)).readAllBytes());
            return null;
        }).when(storageTypeService).saveJobArtifactsStream(eq(orgId.toString()), eq(wsId.toString()), eq(jobId),
                eq(planStepId.toString()), any(InputStream.class), anyLong());

        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/artifacts/content",
                        orgId, wsId, jobId)
                        .principal(executorServiceAuth(planStepId))
                        .content(bundle))
                .andExpect(status().isNoContent());

        when(storageTypeService.openJobArtifactsStream(orgId.toString(), wsId.toString(), jobId, planStepId.toString()))
                .thenReturn(Optional.of(new ByteArrayInputStream(bundle)));
        ResponseEntity<StreamingResponseBody> streamResp = controller.downloadArtifactsContent(
                orgId.toString(), wsId.toString(), "42", executorServiceAuth(applyStepId));
        assertEquals(HttpStatus.OK, streamResp.getStatusCode());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        streamResp.getBody().writeTo(out);
        assertArrayEquals(bundle, out.toByteArray());

        when(storageTypeService.openJobArtifactsStream(orgId.toString(), wsId.toString(), jobId, planStepId.toString()))
                .thenReturn(Optional.empty());
        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/artifacts/content",
                        orgId, wsId, jobId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isNotFound());

        mockMvc.perform(delete("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/artifacts/content",
                        orgId, wsId, jobId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/artifacts",
                        orgId, wsId, jobId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isNoContent());

        verify(storageTypeService, times(2)).deleteJobArtifacts(orgId.toString(), wsId.toString(), jobId);
    }

    @Test
    void enforcesAuthorizationBoundaries() throws Exception {
        mockBoundJob();

        // Wrong token type (WORKSPACE_EXECUTOR instead of EXECUTOR_SERVICE)
        JwtAuthenticationToken workspaceToken = jwtAuth(Map.of(
                "iss", "TerrakubeInternal",
                "sub", "TerrakubeInternal (Workspace)",
                "organizationId", orgId.toString(),
                "workspaceId", wsId.toString(),
                "jobId", "42",
                "stepId", planStepId.toString()));

        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan",
                        orgId, wsId, jobId, planStepId)
                        .principal(workspaceToken).header("X-Terrakube-Delivery", "direct"))
                .andExpect(status().isForbidden());
        verify(storageTypeService, never()).signPlan(any(), any(), any(), any(), anyBoolean(), any());
        verify(storageTypeService, never()).openPlan(any(), any(), any(), any(), anyBoolean());

        // Different stepId cannot overwrite another step's plan or output
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan",
                        orgId, wsId, jobId, planStepId)
                        .principal(executorServiceAuth(applyStepId))
                        .content("tampered".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isForbidden());

        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/job/{job}/step/{step}/output",
                        orgId, jobId, planStepId)
                        .principal(executorServiceAuth(applyStepId))
                        .content("tampered".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isForbidden());

        // Wrong workspace ID rejected
        UUID otherWs = UUID.randomUUID();
        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/artifacts/download-url",
                        orgId, otherWs, jobId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isForbidden());

        // Wrong job ID rejected
        mockMvc.perform(delete("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/artifacts",
                        orgId, wsId, 999)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isForbidden());

        verifyNoInteractions(storageTypeService);
    }

    @Test
    void rejectsInvalidPathParametersAndOversizedPayloads() throws Exception {
        mockBoundJob();

        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/job/{job}/step/{step}/output-parts/0",
                        orgId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId))
                        .content("x".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan",
                        "not-a-uuid", wsId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId)))
                .andExpect(status().isBadRequest());

        // Content-Length header exceeding 512 bytes for plan upload -> 413
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan",
                        orgId, wsId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId))
                        .content(new byte[600]))
                .andExpect(status().isPayloadTooLarge());

        // Unbounded/chunked stream exceeding limit -> SizeLimitedInputStream throws PayloadTooLargeException -> 413
        MockHttpServletRequest chunkedReq = new MockHttpServletRequest() {
            @Override
            public long getContentLengthLong() {
                return -1L;
            }
        };
        chunkedReq.setContent(new byte[1500]);
        assertThrows(PayloadTooLargeException.class, () ->
                controller.uploadArtifactsContent(orgId.toString(), wsId.toString(), "42",
                        executorServiceAuth(planStepId), chunkedReq));

        // Direct controller method validation when Content-Length header absent
        assertThrows(ResponseStatusException.class, () ->
                controller.deliverPlan("bad", wsId.toString(), "42", planStepId.toString(), "plan",
                        executorServiceAuth(planStepId), chunkedReq, new org.springframework.mock.web.MockHttpServletResponse()));
    }

    @Test
    void enforcesLifecycleChecksAndAllowsHeadlessDriftPlanRead() throws Exception {
        Job boundJob = mockBoundJob();
        io.terrakube.api.repository.StepRepository stepRepo = mock(io.terrakube.api.repository.StepRepository.class);
        controller.setStepRepository(stepRepo);

        io.terrakube.api.rs.job.step.Step activeStep = new io.terrakube.api.rs.job.step.Step();
        activeStep.setId(planStepId);
        activeStep.setStatus(JobStatus.running);
        activeStep.setJob(boundJob);
        when(stepRepo.findById(planStepId)).thenReturn(Optional.of(activeStep));

        // waitingApproval job must be blocked from writing plans or outputs
        boundJob.setStatus(JobStatus.waitingApproval);
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan",
                        orgId, wsId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId))
                        .content("tampered".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isForbidden());

        // Rejected job still allows onReject step output upload, but blocks plan upload
        boundJob.setStatus(JobStatus.rejected);
        activeStep.setStatus(JobStatus.failed);
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan",
                        orgId, wsId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId))
                        .content("tampered".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isForbidden());
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/job/{job}/step/{step}/output",
                        orgId, jobId, planStepId)
                        .principal(executorServiceAuth(planStepId))
                        .content("onReject log".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isNoContent());

        // Headless OPA drift evaluation: Job #42 reading Job #10's referenced plan succeeds, unreferenced Job #11 fails
        boundJob.setStatus(JobStatus.running);
        UUID driftStepId = UUID.randomUUID();
        boundJob.setTerraformPlan("https://api.example/tfstate/v1/organization/" + orgId
                + "/workspace/" + wsId + "/jobId/10/step/" + driftStepId + "/terraform.tfstate");
        var reader = new io.terrakube.api.rs.job.step.Step();
        reader.setJob(boundJob);
        reader.setStatus(JobStatus.running);
        when(stepRepo.findById(applyStepId)).thenReturn(Optional.of(reader));
        var producer = new Job();
        producer.setId(10);
        producer.setWorkspace(boundJob.getWorkspace());
        producer.setOrganization(boundJob.getOrganization());
        producer.setStatus(JobStatus.completed);
        var source = new io.terrakube.api.rs.job.step.Step();
        source.setJob(producer);
        source.setStatus(JobStatus.completed);
        when(stepRepo.findById(driftStepId)).thenReturn(Optional.of(source));
        controller.tclService = mock(io.terrakube.api.plugin.scheduler.job.tcl.TclService.class);
        when(controller.tclService.getFlowTypeForStep(boundJob, 0)).thenReturn("policyEvaluation");
        when(controller.tclService.getFlowTypeForStep(producer, 0)).thenReturn("terraformPlan");
        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan-json",
                        orgId, wsId, 10, driftStepId).principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isForbidden());
        boundJob.setEvaluationSourceStep(ExecutorStorageController.sourceStep(boundJob.getTerraformPlan()));
        when(storageTypeService.openPlan(orgId.toString(), wsId.toString(), "10", driftStepId.toString(), true))
                .thenReturn(Optional.of(new java.io.ByteArrayInputStream("{\"format_version\":\"1.2\"}".getBytes(StandardCharsets.UTF_8))));

        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan-json",
                        orgId, wsId, 10, driftStepId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isOk());

        when(controller.tclService.getFlowTypeForStep(producer, 0)).thenReturn("terraformPlanDestroy");
        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan-json",
                        orgId, wsId, 10, driftStepId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isOk());

        Workspace otherWorkspace = new Workspace();
        otherWorkspace.setId(UUID.randomUUID());
        producer.setWorkspace(otherWorkspace);
        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan-json",
                        orgId, wsId, 10, driftStepId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isForbidden());

        producer.setWorkspace(boundJob.getWorkspace());
        when(controller.tclService.getFlowTypeForStep(producer, 0)).thenReturn("terraformApply");
        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan-json",
                        orgId, wsId, 10, driftStepId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/step/{step}/plan-json",
                        orgId, wsId, 11, driftStepId)
                        .principal(executorServiceAuth(applyStepId)))
                .andExpect(status().isForbidden());
    }

    @Test
    void uploadsStateJsonAndRawStateWithinJobWorkspaceScope() throws Exception {
        mockBoundJob();
        StateService stateService = mock(StateService.class);
        when(stateService.isStepWriteAuthorized(applyStepId)).thenReturn(true);
        controller.setStateService(stateService);

        UUID stateId = UUID.randomUUID();
        String jsonState = "{\"values\":{}}";
        String rawState = "{\"version\":4}";

        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/state/{stateId}.json",
                        orgId, wsId, jobId, stateId)
                        .principal(executorServiceAuth(applyStepId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonState))
                .andExpect(status().isNoContent());

        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/state/{stateId}.raw.json",
                        orgId, wsId, jobId, stateId)
                        .principal(executorServiceAuth(applyStepId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawState))
                .andExpect(status().isNoContent());

        verify(storageTypeService).saveTerraformStateJsonHistory(
                eq(orgId.toString()), eq(wsId.toString()), eq(stateId.toString()), any(), eq((long) jsonState.length()));
        verify(storageTypeService).saveRawStateHistory(
                eq(orgId.toString()), eq(wsId.toString()), eq(stateId.toString()), any(), eq((long) rawState.length()));
        verify(storageTypeService, never()).uploadState(any(), any(), any(), any());

        // Blank raw state rejected before hitting storage
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/state/{stateId}.raw.json",
                        orgId, wsId, jobId, UUID.randomUUID())
                        .principal(executorServiceAuth(applyStepId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("   "))
                .andExpect(status().isBadRequest());

        // Read-only step (e.g. terraformPlan) blocked by StateService.isStepWriteAuthorized
        when(stateService.isStepWriteAuthorized(planStepId)).thenReturn(false);
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/state/{stateId}.raw.json",
                        orgId, wsId, jobId, UUID.randomUUID())
                        .principal(executorServiceAuth(planStepId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawState))
                .andExpect(status().isForbidden());

        // Missing StateService fails closed
        controller.setStateService(null);
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/state/{stateId}.raw.json",
                        orgId, wsId, jobId, UUID.randomUUID())
                        .principal(executorServiceAuth(applyStepId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawState))
                .andExpect(status().isForbidden());
        controller.setStateService(stateService);

        // Duplicate history ID returns 409 Conflict
        UUID duplicateId = UUID.randomUUID();
        doThrow(new StateHistoryAlreadyExistsException("duplicate"))
                .when(storageTypeService)
                .saveRawStateHistory(eq(orgId.toString()), eq(wsId.toString()), eq(duplicateId.toString()), any(), anyLong());
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/state/{stateId}.raw.json",
                        orgId, wsId, jobId, duplicateId)
                        .principal(executorServiceAuth(applyStepId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawState))
                .andExpect(status().isConflict());

        // Invalid UUID rejected
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/state/{stateId}.json",
                        orgId, wsId, jobId, "not-a-uuid")
                        .principal(executorServiceAuth(applyStepId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonState))
                .andExpect(status().isBadRequest());

        // Wrong workspace rejected
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/state/{stateId}.raw.json",
                        orgId, UUID.randomUUID(), jobId, stateId)
                        .principal(executorServiceAuth(applyStepId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawState))
                .andExpect(status().isForbidden());

        // Oversized payload rejected
        mockMvc.perform(put("/api/v1/internal/storage/organization/{org}/workspace/{ws}/job/{job}/state/{stateId}.json",
                        orgId, wsId, jobId, stateId)
                        .principal(executorServiceAuth(applyStepId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(new byte[600]))
                .andExpect(status().isPayloadTooLarge());
    }
}
