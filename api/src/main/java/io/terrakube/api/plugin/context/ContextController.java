package io.terrakube.api.plugin.context;

import com.fasterxml.jackson.core.JacksonException;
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
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.plugin.streaming.StreamingService;

import io.terrakube.api.plugin.security.job.JobLogAccessService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

import java.util.Set;
import java.io.IOException;
import java.security.Principal;

@Slf4j
@RestController
@RequestMapping("/context/v1")
public class ContextController {
    private static final String PENDING_BODY = "{\"structuredOutputStatus\":{\"state\":\"PENDING\"}}";

    private final ContextSanitizer contextSanitizer;

    private final StreamingService streamingService;

    private final ContextReadService contextReadService;

    private final ContextWriteService contextWriteService;

    private final ContextProperties contextProperties;

    private final io.terrakube.api.plugin.policy.PolicyEvaluationService policyEvaluationService;

    private final JobLogAccessService jobLogAccessService;

    private final AuthenticatedUser authenticatedUser;

    private final ObjectMapper objectMapper;

    private final PlanSummaryRecorder planSummaryRecorder;

    @Autowired
    public ContextController(
            ContextSanitizer contextSanitizer,
            StreamingService streamingService,
            ContextReadService contextReadService,
            ContextWriteService contextWriteService,
            ContextProperties contextProperties,
            io.terrakube.api.plugin.policy.PolicyEvaluationService policyEvaluationService,
            JobLogAccessService jobLogAccessService,
            AuthenticatedUser authenticatedUser,
            ObjectMapper objectMapper,
            PlanSummaryRecorder planSummaryRecorder) {
        this.contextSanitizer = contextSanitizer;
        this.streamingService = streamingService;
        this.contextReadService = contextReadService;
        this.contextWriteService = contextWriteService;
        this.contextProperties = contextProperties;
        this.policyEvaluationService = policyEvaluationService;
        this.jobLogAccessService = jobLogAccessService;
        this.authenticatedUser = authenticatedUser;
        this.objectMapper = objectMapper;
        this.planSummaryRecorder = planSummaryRecorder;
    }

    public ResponseEntity<String> getContext(int jobId) {
        return getContext(jobId, (Principal) null);
    }

    @GetMapping(value = "/{jobId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> getContext(@PathVariable("jobId") int jobId, Principal principal) {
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
        String context;
        try {
            context = executor ? contextReadService.readFresh(jobId) : contextReadService.read(jobId);
        } catch (RuntimeException e) {
            log.warn("Controlled context-read failure for job {}: {}", jobId, e.getMessage());
            return unavailable();
        }

        // A missing object is "not persisted yet", distinct from an empty plan and from an outage.
        if (context == null || context.isBlank()) {
            return new ResponseEntity<>(PENDING_BODY, HttpStatus.OK);
        }

        try {
            return new ResponseEntity<>(contextSanitizer.sanitize(context), HttpStatus.OK);
        } catch (IOException e) {
            log.warn("Controlled failure sanitizing context for job {}: {}", jobId, e.getMessage());
            return unavailable();
        }
    }

    private ResponseEntity<String> unavailable() {
        int retryAfter = contextProperties.getRetryAfterSeconds();
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", String.valueOf(retryAfter))
                .body("{\"structuredOutputStatus\":{\"state\":\"UNAVAILABLE\"},\"retryAfterSeconds\":" + retryAfter + "}");
    }

    public ResponseEntity<String> saveContext(int jobId, String context) {
        return saveContext(jobId, context, (Principal) null);
    }

    @PostMapping(value = "/{jobId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveContext(@PathVariable("jobId") int jobId, @RequestBody String context, Principal principal) {
        Authentication authentication = principal instanceof Authentication a ? a : null;
        if (jobLogAccessService != null && !jobLogAccessService.canWriteContext(authentication, jobId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        ObjectNode incoming;
        try {
            if (!(objectMapper.readTree(context) instanceof ObjectNode document)) {
                log.warn("Context payload for job {} is not a JSON object", jobId);
                return new ResponseEntity<>("{}", HttpStatus.BAD_REQUEST);
            }
            incoming = document;
        } catch (JacksonException e) {
            log.warn("Invalid context payload for job {}", jobId, e);
            return new ResponseEntity<>("{}", HttpStatus.BAD_REQUEST);
        }

        ContextWriteService.ReplaceResult result;
        try {
            // The runner token of a step is in the hands of the code the step runs. It shares the context
            // with the executor, but what the executor records there stays the executor's.
            result = contextWriteService.replace(jobId, incoming,
                    isRunner(authentication) ? ContextController::isExecutorOwned : key -> false);
        } catch (ResponseStatusException e) {
            return new ResponseEntity<>("{}", e.getStatusCode());
        } catch (IOException | RuntimeException e) {
            // Includes a context write lock that could not be taken in time.
            log.warn("Controlled failure saving context for job {}: {}", jobId, e.getMessage());
            return unavailable();
        }
        // Runs after the write lock is released, so it is not held during policy processing.
        if (policyEvaluationService != null && result.policyChanged()) {
            policyEvaluationService.processPolicyEvaluationContext(jobId, result.saved());
        }
        return new ResponseEntity<>(result.saved(), HttpStatus.OK);
    }

    public ResponseEntity<String> patchContext(int jobId, String patch) {
        return patchContext(jobId, patch, (Principal) null);
    }

    /**
     * Sets individual context entries ({@code {"revision": n, "set": {path: value|null}}}). An entry
     * older than or equal to the one stored is skipped, so a retried or reordered write is a no-op.
     */
    @PostMapping(value = "/{jobId}/patch", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> patchContext(@PathVariable("jobId") int jobId, @RequestBody String patch, Principal principal) {
        Authentication authentication = principal instanceof Authentication a ? a : null;
        if (jobLogAccessService != null && !jobLogAccessService.canWriteContext(authentication, jobId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        // Validated before the write lock is taken.
        ContextPatchApplier.Patch parsed;
        JsonNode body;
        try {
            body = objectMapper.readTree(patch);
            parsed = ContextPatchApplier.parse(body, System.currentTimeMillis());
        } catch (JacksonException | InvalidContextPatchException e) {
            log.warn("Invalid context patch for job {}", jobId);
            return new ResponseEntity<>("{}", HttpStatus.BAD_REQUEST);
        }
        if (isRunner(authentication) && parsed.set().properties().stream().anyMatch(entry -> isExecutorOwned(entry.getKey()))) {
            log.warn("Runner token of job {} refused a context patch of an entry the executor owns", jobId);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        ContextWriteService.PatchResult result;
        try {
            result = contextWriteService.patch(jobId, parsed);
        } catch (ResponseStatusException e) {
            return new ResponseEntity<>("{}", e.getStatusCode());
        } catch (IOException | RuntimeException e) {
            log.warn("Controlled failure patching context for job {}: {}", jobId, e.getMessage());
            return unavailable();
        }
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
        return new ResponseEntity<>("{\"applied\":" + result.applied().size() + ",\"skipped\":" + result.skipped() + "}", HttpStatus.OK);
    }

    // What the executor records about a run: the result of its policy checks, which decides whether the run
    // can be approved, step-scoped Infracost estimates ("infracost/<stepId>"), which drive workspace cost
    // tracking, PR comments, and notifications, and the plan, apply and output values that the person who
    // approves it reads. The code of a step cannot rewrite them with its runner token. Legacy top-level
    // "infracost" remains writable for older Groovy templates (Context.saveFile).
    static final Set<String> EXECUTOR_OWNED_KEYS = Set.of("policyEvaluation", "planStructuredOutput",
            "planRenderedText", "applyStructuredOutput", "structuredOutputStatus", "jobDiagnostics",
            "terraformOutputs");

    // A patch names an entry as "key" or "key/child".
    static boolean isExecutorOwned(String path) {
        if (path == null) {
            return false;
        }
        if (path.startsWith("infracost/")) {
            return true;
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
