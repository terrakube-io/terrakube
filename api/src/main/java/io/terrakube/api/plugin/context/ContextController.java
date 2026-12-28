package io.terrakube.api.plugin.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yahoo.elide.core.security.User;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import io.terrakube.api.plugin.logs.LogsService;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.plugin.streaming.StreamingService;

import io.terrakube.api.plugin.security.job.JobLogAccessService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

import java.util.Set;
import java.io.IOException;
import java.security.Principal;
import java.nio.charset.StandardCharsets;

@Slf4j
@RestController
@RequestMapping("/context/v1")
public class ContextController {
    private static final String PENDING_BODY = "{\"structuredOutputStatus\":{\"state\":\"PENDING\"}}";

    private final ContextSanitizer contextSanitizer;

    private final StreamingService streamingService;

    private final ContextReadService contextReadService;

    private final ContextWriteService contextWriteService;

    private final io.terrakube.api.plugin.policy.PolicyEvaluationService policyEvaluationService;

    private final JobLogAccessService jobLogAccessService;

    private final AuthenticatedUser authenticatedUser;

    private final ObjectMapper objectMapper;

    private final PlanSummaryRecorder planSummaryRecorder;

    private final LogsService logsService;

    @Autowired
    public ContextController(
            ContextSanitizer contextSanitizer,
            StreamingService streamingService,
            ContextReadService contextReadService,
            ContextWriteService contextWriteService,
            io.terrakube.api.plugin.policy.PolicyEvaluationService policyEvaluationService,
            JobLogAccessService jobLogAccessService,
            AuthenticatedUser authenticatedUser,
            ObjectMapper objectMapper,
            PlanSummaryRecorder planSummaryRecorder,
            LogsService logsService) {
        this.contextSanitizer = contextSanitizer;
        this.streamingService = streamingService;
        this.contextReadService = contextReadService;
        this.contextWriteService = contextWriteService;
        this.policyEvaluationService = policyEvaluationService;
        this.jobLogAccessService = jobLogAccessService;
        this.authenticatedUser = authenticatedUser;
        this.objectMapper = objectMapper;
        this.planSummaryRecorder = planSummaryRecorder;
        this.logsService = logsService;
    }

    static final class InvalidContextPayloadException extends RuntimeException {
        InvalidContextPayloadException(String message) {
            super(message);
        }
    }

    public ResponseEntity<String> getContext(int jobId) throws IOException {
        return getContext(jobId, (Principal) null);
    }

    // Not an HTTP endpoint itself (see getContextHttp below for that) - computes the body and
    // status so a direct, in-process caller (several unit tests call this exact method) still gets
    // a plain ResponseEntity<String>, unaffected by how the real HTTP response gets written.
    ResponseEntity<String> getContext(int jobId, Principal principal) throws IOException {
        Authentication authentication = principal instanceof Authentication a ? a : null;
        if (jobLogAccessService != null) {
            JobLogAccessService.LogAccessResult access = jobLogAccessService.checkJobAccess(authentication, jobId);
            if (access == JobLogAccessService.LogAccessResult.NOT_FOUND) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
            }
            if (access == JobLogAccessService.LogAccessResult.FORBIDDEN) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
            }
        }

        // The executor's only read is the apply step seeding from the plan output, which must see the
        // latest document rather than a stale per-pod cache entry; only UI polling is served from the cache.
        boolean executor = principal != null && authenticatedUser != null && authenticatedUser.isServiceAccountInternal(new User(principal));
        String context = executor ? contextReadService.readFresh(jobId) : contextReadService.read(jobId);

        // A missing object is "not persisted yet", distinct from an empty plan and from an outage.
        if (context == null || context.isBlank()) {
            return new ResponseEntity<>(PENDING_BODY, HttpStatus.OK);
        }

        return new ResponseEntity<>(contextSanitizer.sanitize(context), HttpStatus.OK);
    }

    // Tomcat (the real embedded server; some tests run under embedded Jetty, which behaves
    // differently here) will not compress a response that already carries an explicit
    // Content-Length, and a ResponseEntity<String> body gets one by default from Spring's message
    // converter - confirmed live at every size from 8 KB to 7.26 MB, no Content-Encoding header
    // despite a qualifying content type and size well over server.compression.min-response-size.
    // Streaming the same body instead never commits a Content-Length, so compression can apply.
    // See docs/ops/api-response-compression.md.
    @GetMapping(value = "/{jobId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<StreamingResponseBody> getContextHttp(@PathVariable("jobId") int jobId, Principal principal) throws IOException {
        ResponseEntity<String> inner = getContext(jobId, principal);
        String body = inner.getBody();
        StreamingResponseBody streamingBody = body == null ? null : outputStream -> outputStream.write(body.getBytes(StandardCharsets.UTF_8));
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(inner.getStatusCode());
        if (streamingBody != null) {
            builder = builder.contentType(MediaType.APPLICATION_JSON);
        }
        return builder.body(streamingBody);
    }

    public ResponseEntity<String> saveContext(int jobId, String context) throws IOException {
        return saveContext(jobId, context, (Principal) null);
    }

    @PostMapping(value = "/{jobId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveContext(@PathVariable("jobId") int jobId, @RequestBody String context, Principal principal) throws IOException {
        Authentication authentication = principal instanceof Authentication a ? a : null;
        if (jobLogAccessService != null && !jobLogAccessService.canWriteContext(authentication, jobId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        if (!(objectMapper.readTree(context) instanceof ObjectNode incoming)) {
            throw new InvalidContextPayloadException("Context payload for job " + jobId + " is not a JSON object");
        }

        // The runner token of a step is in the hands of the code the step runs. It shares the context
        // with the executor, but what the executor records there stays the executor's.
        ContextWriteService.ReplaceResult result = contextWriteService.replace(jobId, incoming,
                isRunner(authentication) ? EXECUTOR_OWNED_KEYS : Set.of());
        // Runs after the write lock is released, so it is not held during policy processing.
        if (policyEvaluationService != null && result.policyChanged()) {
            policyEvaluationService.processPolicyEvaluationContext(jobId, result.saved());
        }
        return new ResponseEntity<>(result.saved(), HttpStatus.OK);
    }

    public ResponseEntity<String> patchContext(int jobId, String patch) throws IOException {
        return patchContext(jobId, patch, (Principal) null);
    }

    /**
     * Sets individual context entries ({@code {"revision": n, "set": {path: value|null}}}). An entry
     * older than or equal to the one stored is skipped, so a retried or reordered write is a no-op.
     */
    @PostMapping(value = "/{jobId}/patch", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> patchContext(@PathVariable("jobId") int jobId, @RequestBody String patch, Principal principal) throws IOException {
        Authentication authentication = principal instanceof Authentication a ? a : null;
        if (jobLogAccessService != null && !jobLogAccessService.canWriteContext(authentication, jobId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        // Validated before the write lock is taken.
        JsonNode body = objectMapper.readTree(patch);
        ContextPatchApplier.Patch parsed = ContextPatchApplier.parse(body, System.currentTimeMillis());
        if (isRunner(authentication) && parsed.set().properties().stream().anyMatch(entry -> isExecutorOwned(entry.getKey()))) {
            log.warn("Runner token of job {} refused a context patch of an entry the executor owns", jobId);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        ContextWriteService.PatchResult result = contextWriteService.patch(jobId, parsed);
        if (policyEvaluationService != null && result.applied().contains("policyEvaluation")) {
            policyEvaluationService.processPolicyEvaluationContext(jobId, result.context());
        }
        // Only when the plan was stored by this patch, so a retried or reordered write does not count twice.
        if (planSummaryRecorder != null && result.applied().stream().anyMatch(key -> key.startsWith(PlanSummaryRecorder.PLAN_KEY))) {
            try {
                planSummaryRecorder.recordFromPatch(jobId, body);
            } catch (RuntimeException e) {
                // A summary is a convenience for the run list and must never fail the executor's write.
                log.warn("Could not record the plan summary of job {}: {}", jobId, e.getMessage());
            }
        }
        publishLiveContextUpdate(jobId, result);
        return new ResponseEntity<>("{\"applied\":" + result.applied().size() + ",\"skipped\":" + result.skipped() + "}", HttpStatus.OK);
    }

    private void publishLiveContextUpdate(int jobId, ContextWriteService.PatchResult result) {
        if (result.applied().isEmpty()
                || (result.document() == null && (result.context() == null || result.context().isBlank()))) {
            return;
        }
        String stepId = null;
        String phase = null;
        for (String appliedKey : result.applied()) {
            if (appliedKey.startsWith("planStructuredOutput/")) {
                stepId = appliedKey.substring("planStructuredOutput/".length());
                phase = "plan";
            } else if (appliedKey.startsWith("applyStructuredOutput/")) {
                stepId = appliedKey.substring("applyStructuredOutput/".length());
                phase = "apply";
            } else if (appliedKey.startsWith("jobDiagnostics/") && stepId == null) {
                stepId = appliedKey.substring("jobDiagnostics/".length());
            }
        }
        if (stepId == null || stepId.isBlank()) {
            return;
        }
        try {
            JsonNode mergedContext = result.document() != null
                    ? result.document()
                    : objectMapper.readTree(result.context());
            if (phase == null) {
                String statusPhase = mergedContext.path("structuredOutputStatus").path("phase").asText("");
                if ("plan".equals(statusPhase) || "apply".equals(statusPhase)) {
                    phase = statusPhase;
                } else if (mergedContext.path("applyStructuredOutput").has(stepId)) {
                    phase = "apply";
                } else if (mergedContext.path("planStructuredOutput").has(stepId)) {
                    phase = "plan";
                } else {
                    phase = "apply";
                }
            }
            String structuredGroupKey = "plan".equals(phase) ? "planStructuredOutput" : "applyStructuredOutput";
            JsonNode changesNode = mergedContext.path(structuredGroupKey).path(stepId);
            JsonNode diagnosticsNode = mergedContext.path("jobDiagnostics").path(stepId);

            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("phase", phase);
            if (!changesNode.isMissingNode() && !changesNode.isNull()) {
                ObjectNode changesMap = payload.putObject("changes");
                changesMap.set(stepId, changesNode);
            }
            if (!diagnosticsNode.isMissingNode() && !diagnosticsNode.isNull()) {
                ObjectNode diagnosticsMap = payload.putObject("jobDiagnostics");
                diagnosticsMap.set(stepId, diagnosticsNode);
            }

            String sanitizedPayload = contextSanitizer.sanitize(objectMapper.writeValueAsString(payload));
            logsService.publishContextUpdate(jobId, stepId, sanitizedPayload);
        } catch (java.io.IOException | RuntimeException e) {
            // Best-effort: live SSE publication must never fail a successful context write.
            log.warn("Could not publish live context SSE update for job {} step {}: {}", jobId, stepId, e.getMessage());
        }
    }

    // What the executor records about a run: the result of its policy checks, which decides whether the run
    // can be approved, step-scoped Infracost estimates ("infracostSteps/<stepId>"), which drive workspace cost
    // tracking, PR comments, and notifications, and the plan, apply and output values that the person who
    // approves it reads. The code of a step cannot rewrite them with its runner token. Legacy top-level
    // "infracost" remains writable for older Groovy templates (Context.saveFile).
    static final Set<String> EXECUTOR_OWNED_KEYS = Set.of("policyEvaluation", "planStructuredOutput",
            "planRenderedText", "applyStructuredOutput", "structuredOutputStatus", "jobDiagnostics",
            "terraformOutputs", "infracostSteps");

    // A patch names an entry as "key" or "key/child".
    static boolean isExecutorOwned(String path) {
        if (path == null) {
            return false;
        }
        int slash = path.indexOf('/');
        return EXECUTOR_OWNED_KEYS.contains(slash < 0 ? path : path.substring(0, slash));
    }

    private boolean isRunner(Authentication authentication) {
        return jobLogAccessService != null && jobLogAccessService.isRunner(authentication);
    }

    public SseEmitter streamContext(String jobId, String lastEventId) {
        return streamContext(jobId, lastEventId, (Principal) null);
    }

    @GetMapping(value = "/{jobId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamContext(
            @PathVariable("jobId") String jobId,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            Principal principal) {
        Authentication authentication = principal instanceof Authentication a ? a : null;
        if (jobLogAccessService != null) {
            int intJobId;
            try {
                intJobId = Integer.parseInt(jobId);
            } catch (NumberFormatException e) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Invalid jobId");
            }
            JobLogAccessService.LogAccessResult access = jobLogAccessService.checkJobAccess(authentication, intJobId);
            if (access == JobLogAccessService.LogAccessResult.NOT_FOUND) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Job not found");
            }
            if (access == JobLogAccessService.LogAccessResult.FORBIDDEN) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Access denied");
            }
        }

        SseEmitter emitter = new SseEmitter(0L);
        streamingService.streamJobContextAsync(jobId, emitter, parseResumeId(lastEventId), contextSanitizer);
        return emitter;
    }

    private RecordId parseResumeId(String lastEventId) {
        if (!StringUtils.hasText(lastEventId)) {
            return RecordId.of("0-0");
        }
        try {
            if (!lastEventId.matches("\\d+(-\\d+)?")) {
                // e.g. "*" parses as a RecordId but carries no position.
                throw new IllegalArgumentException("not a stream position");
            }
            return RecordId.of(lastEventId);
        } catch (IllegalArgumentException e) {
            log.warn("Ignoring unparseable Last-Event-ID '{}': {}", lastEventId, e.getMessage());
            return RecordId.of("0-0");
        }
    }
}
