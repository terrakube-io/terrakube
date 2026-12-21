package io.terrakube.api.plugin.storage.controller;

import io.terrakube.api.plugin.logs.StepLogService;
import io.terrakube.api.plugin.logs.StepLogUnavailableException;
import io.terrakube.api.plugin.storage.model.StepOutputStream;
import io.terrakube.api.plugin.streaming.JobLogBroadcasterRegistry;
import io.terrakube.api.plugin.streaming.SseCapacityExceededException;
import io.terrakube.api.plugin.streaming.StreamingService;
import io.terrakube.api.plugin.security.job.JobLogAccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.ByteArrayInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class TerraformOutputControllerTest {

    @Mock StepLogService stepLogService;
    @Mock StreamingService streamingService;
    @Mock JobLogBroadcasterRegistry broadcasterRegistry;
    @Mock JobLogAccessService jobLogAccessService;

    @InjectMocks TerraformOutputController controller;

    @BeforeEach
    void setUp() {
        lenient().when(jobLogAccessService.checkAccess(any(), any(), any(), any()))
                .thenReturn(JobLogAccessService.LogAccessResult.ALLOWED);
    }

    @Test
    void returns403WhenAccessIsForbidden() {
        when(jobLogAccessService.checkAccess(any(), eq("o"), eq("j"), eq("s")))
                .thenReturn(JobLogAccessService.LogAccessResult.FORBIDDEN);

        ResponseEntity<?> response = controller.getFile("o", "j", "s", null, null);

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }

    @Test
    void streamOutputThrows403WhenAccessIsForbidden() {
        when(jobLogAccessService.checkAccess(any(), eq("o"), eq("j"), eq("s")))
                .thenReturn(JobLogAccessService.LogAccessResult.FORBIDDEN);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                controller.streamOutput("o", "j", "s", null, null));

        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
    }

    @Test
    void returns404WhenJobOrStepAccessNotFound() {
        when(jobLogAccessService.checkAccess(any(), eq("o"), eq("j"), eq("s")))
                .thenReturn(JobLogAccessService.LogAccessResult.NOT_FOUND);

        ResponseEntity<?> response = controller.getFile("o", "j", "s", null, null);

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    void streamOutputThrows404WhenJobOrStepAccessNotFound() {
        when(jobLogAccessService.checkAccess(any(), eq("o"), eq("j"), eq("s")))
                .thenReturn(JobLogAccessService.LogAccessResult.NOT_FOUND);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                controller.streamOutput("o", "j", "s", null, null));

        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
    }

    @Test
    void returns404WhenTerminalStepHasNoObject() {
        when(streamingService.getCurrentLogs("s", "")).thenReturn("");
        when(stepLogService.resolve("o", "j", "s")).thenReturn(StepLogService.StepLog.missing());

        ResponseEntity<?> response = controller.getFile("o", "j", "s", null, null);

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    void stepLogUnavailableMapsToControlled503WithRetryHint() {
        ResponseEntity<?> response = new TerraformStateExceptionHandler().handleStepLogUnavailable(
                new StepLogUnavailableException("step log read failed", new RuntimeException("S3 timeout")));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertEquals("5", response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
    }

    @Test
    void returnsCachedBytesWithImmutableCacheHeaderForTerminalStep() {
        when(streamingService.getCurrentLogs("s", "")).thenReturn("");
        byte[] body = "done".getBytes();
        when(stepLogService.resolve("o", "j", "s")).thenReturn(StepLogService.StepLog.cached(body));

        ResponseEntity<?> response = controller.getFile("o", "j", "s", null, null);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("public, max-age=31536000, immutable", response.getHeaders().getCacheControl());
        assertEquals("bytes", response.getHeaders().getFirst(HttpHeaders.ACCEPT_RANGES));
    }

    @Test
    void marksArchivedPartsOfAStepWithoutItsFinalOutputAsIncompleteAndNotCacheable() {
        when(streamingService.getCurrentLogs("s", "")).thenReturn("");
        when(stepLogService.resolve("o", "j", "s")).thenReturn(StepLogService.StepLog.incompleteCached("partial".getBytes()));

        ResponseEntity<?> response = controller.getFile("o", "j", "s", null, null);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("true", response.getHeaders().getFirst("X-Terrakube-Output-Incomplete"));
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertEquals("X-Terrakube-Output-Incomplete", response.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS));
        assertEquals("partial", new String((byte[]) response.getBody()));
    }

    @Test
    void aRangeOfIncompleteOutputKeepsTheMarker() {
        when(streamingService.getCurrentLogs("s", "")).thenReturn("");
        when(stepLogService.resolve("o", "j", "s")).thenReturn(StepLogService.StepLog.incompleteCached("0123456789".getBytes()));

        ResponseEntity<?> response = controller.getFile("o", "j", "s", "bytes=-3", null);

        assertEquals(HttpStatus.PARTIAL_CONTENT, response.getStatusCode());
        assertEquals("true", response.getHeaders().getFirst("X-Terrakube-Output-Incomplete"));
        assertEquals("789", new String((byte[]) response.getBody()));
    }

    @Test
    void largeIncompleteOutputIsStreamedFromTheParts() {
        when(streamingService.getCurrentLogs("s", "")).thenReturn("");
        when(stepLogService.resolve("o", "j", "s")).thenReturn(StepLogService.StepLog.incompleteStreamable(50_000_000L));
        when(stepLogService.openStream(eq("o"), eq("j"), eq("s"), any(), eq(true)))
                .thenReturn(StepOutputStream.of(new ByteArrayInputStream("joined".getBytes()), 6, 50_000_000L));

        ResponseEntity<?> response = controller.getFile("o", "j", "s", null, null);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("true", response.getHeaders().getFirst("X-Terrakube-Output-Incomplete"));
        assertEquals("no-store", response.getHeaders().getCacheControl());
    }

    @Test
    void completeOutputCarriesNoIncompleteMarker() {
        when(streamingService.getCurrentLogs("s", "")).thenReturn("");
        when(stepLogService.resolve("o", "j", "s")).thenReturn(StepLogService.StepLog.cached("done".getBytes()));

        ResponseEntity<?> response = controller.getFile("o", "j", "s", null, null);

        assertNull(response.getHeaders().getFirst("X-Terrakube-Output-Incomplete"));
    }

    @Test
    void servesLiveRedisLogsWithNoStoreWhenStreamHasData() {
        when(streamingService.getCurrentLogs("s", "")).thenReturn("live line\n");

        ResponseEntity<?> response = controller.getFile("o", "j", "s", null, null);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("no-store", response.getHeaders().getCacheControl());
    }

    @Test
    void slicesCachedBytesForARangeRequestAndReturns206() {
        when(streamingService.getCurrentLogs("s", "")).thenReturn("");
        byte[] body = "0123456789".getBytes();
        when(stepLogService.resolve("o", "j", "s")).thenReturn(StepLogService.StepLog.cached(body));

        ResponseEntity<?> response = controller.getFile("o", "j", "s", "bytes=-3", null);

        assertEquals(HttpStatus.PARTIAL_CONTENT, response.getStatusCode());
        assertEquals("bytes 7-9/10", response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
        assertEquals("789", new String((byte[]) response.getBody()));
    }

    @Test
    void invalidRangeOnCachedBytesFallsBackToFull200() {
        when(streamingService.getCurrentLogs("s", "")).thenReturn("");
        byte[] body = "0123456789".getBytes();
        when(stepLogService.resolve("o", "j", "s")).thenReturn(StepLogService.StepLog.cached(body));

        ResponseEntity<?> response = controller.getFile("o", "j", "s", "bytes=8-2", null);

        assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    void rangeAgainstLargeStreamableObjectDelegatesToOpenStreamWithParsedRange() {
        when(streamingService.getCurrentLogs("s", "")).thenReturn("");
        when(stepLogService.resolve("o", "j", "s")).thenReturn(StepLogService.StepLog.streamable(50_000_000L));
        when(stepLogService.openStream(eq("o"), eq("j"), eq("s"), any(), eq(false)))
                .thenReturn(StepOutputStream.partial(
                        new ByteArrayInputStream("tail".getBytes()), 4,
                        "bytes 49999996-49999999/50000000", 50_000_000L));

        ResponseEntity<?> response = controller.getFile("o", "j", "s", "bytes=-4", null);

        assertEquals(HttpStatus.PARTIAL_CONTENT, response.getStatusCode());
        assertEquals("bytes 49999996-49999999/50000000",
                response.getHeaders().getFirst(HttpHeaders.CONTENT_RANGE));
    }

    @Test
    void streamOutputDelegatesToTheBroadcasterRegistry() {
        SseEmitter emitter = new SseEmitter(0L);
        when(broadcasterRegistry.subscribe(eq("j"), eq("s"), any())).thenReturn(emitter);

        SseEmitter result = controller.streamOutput("o", "j", "s", null, null);

        assertSame(emitter, result);
    }

    @Test
    void sseCapacityExceededMapsTo503WithRetryAfter() {
        ResponseEntity<Void> response = new TerraformStateExceptionHandler().handleSseCapacityExceeded();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertEquals("5", response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
    }

    @Test
    void streamOutputTreatsWildcardLastEventIdAsStart() {
        SseEmitter emitter = new SseEmitter(0L);
        when(broadcasterRegistry.subscribe(eq("j"), eq("s"), any())).thenReturn(emitter);

        controller.streamOutput("o", "j", "s", "*", null);

        org.mockito.Mockito.verify(broadcasterRegistry).subscribe("j", "s",
                org.springframework.data.redis.connection.stream.RecordId.of("0-0"));
    }

    private MockMvc mockMvc() {
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new TerraformStateExceptionHandler())
                .build();
    }

    @Test
    void aRefusedStreamAnswersWithTheStatusAndNoBody() throws Exception {
        when(jobLogAccessService.checkAccess(any(), eq("o"), eq("j"), eq("s")))
                .thenReturn(JobLogAccessService.LogAccessResult.FORBIDDEN);

        mockMvc().perform(get("/tfoutput/v1/organization/o/job/j/step/s/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isForbidden())
                .andExpect(content().string(""));
    }

    @Test
    void aStreamThatTimesOutIsNotAnUnexpectedFailure() throws Exception {
        when(broadcasterRegistry.subscribe(eq("j"), eq("s"), any())).thenThrow(new AsyncRequestTimeoutException());

        mockMvc().perform(get("/tfoutput/v1/organization/o/job/j/step/s/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void anUnexpectedFailureIsAnswered500() throws Exception {
        when(streamingService.getCurrentLogs("s", "")).thenThrow(new IllegalStateException("boom"));

        mockMvc().perform(get("/tfoutput/v1/organization/o/job/j/step/s"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("State operation failed"));
    }
}
