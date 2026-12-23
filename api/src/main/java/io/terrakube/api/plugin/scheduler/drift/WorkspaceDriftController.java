package io.terrakube.api.plugin.scheduler.drift;

import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import io.terrakube.api.plugin.scheduler.ScheduleJobService;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.ExecutionMode;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.workspace.DriftScheduleMode;
import io.terrakube.api.rs.workspace.Workspace;
import lombok.extern.slf4j.Slf4j;
import org.quartz.SchedulerException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.text.ParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Triggers on-demand plan-only drift check runs and resumes auto-paused drift detection for a workspace.
 */
@Slf4j
@RestController
@RequestMapping("/drift/v1/organization/{organizationId}/workspace/{workspaceId}")
public class WorkspaceDriftController {
    private static final String MESSAGE = "message";
    private static final String WORKSPACE_NOT_FOUND = "Workspace not found";

    private final WorkspaceRepository workspaceRepository;
    private final JobRepository jobRepository;
    private final WorkspaceDriftDispatchService workspaceDriftDispatchService;
    private final ScheduleJobService scheduleJobService;

    public WorkspaceDriftController(
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository,
            WorkspaceDriftDispatchService workspaceDriftDispatchService) {
        this(workspaceRepository, jobRepository, workspaceDriftDispatchService, null);
    }

    @Autowired
    public WorkspaceDriftController(
            WorkspaceRepository workspaceRepository,
            JobRepository jobRepository,
            WorkspaceDriftDispatchService workspaceDriftDispatchService,
            ScheduleJobService scheduleJobService) {
        this.workspaceRepository = workspaceRepository;
        this.jobRepository = jobRepository;
        this.workspaceDriftDispatchService = workspaceDriftDispatchService;
        this.scheduleJobService = scheduleJobService;
    }

    @PostMapping(value = "/check", produces = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("@workspaceDriftAccessService.hasDriftCheckPermission(authentication, #organizationId, #workspaceId)")
    public ResponseEntity<Map<String, Object>> triggerDriftCheck(
            @PathVariable("organizationId") String organizationId,
            @PathVariable("workspaceId") String workspaceId,
            Authentication authentication) {
        UUID orgUuid;
        UUID wsUuid;
        try {
            orgUuid = UUID.fromString(organizationId);
            wsUuid = UUID.fromString(workspaceId);
        } catch (IllegalArgumentException _) {
            return ResponseEntity.badRequest().body(Map.of(MESSAGE, "Invalid organizationId or workspaceId UUID format"));
        }

        Optional<Workspace> workspaceOptional = workspaceRepository.findByIdWithExecutionHierarchy(wsUuid);
        if (workspaceOptional.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(MESSAGE, WORKSPACE_NOT_FOUND));
        }

        Workspace workspace = workspaceOptional.get();
        if (workspace.getOrganization() == null || !orgUuid.equals(workspace.getOrganization().getId())) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(MESSAGE, WORKSPACE_NOT_FOUND));
        }

        if (workspace.isDeleted()) {
            return ResponseEntity.badRequest().body(Map.of(MESSAGE, "Workspace is deleted"));
        }

        if (workspace.getEffectiveExecutionMode() == ExecutionMode.local) {
            return ResponseEntity.badRequest()
                    .body(Map.of(MESSAGE, "Drift detection requires remote execution mode"));
        }

        if (workspace.isLocked()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(MESSAGE, "Workspace is currently locked"));
        }

        List<Integer> activeJobs = jobRepository.findActiveJobIdsByWorkspace(workspace.getId().toString());
        if (activeJobs != null && !activeJobs.isEmpty()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of(MESSAGE, "Workspace already has an active job in progress"));
        }

        String username = driftActor(authentication);
        Optional<Job> job = workspaceDriftDispatchService.dispatchDriftCheck(workspace, username);
        if (job.isEmpty()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of(MESSAGE, "Workspace cannot start a drift check right now"));
        }

        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                "jobId", String.valueOf(job.get().getId()),
                "status", job.get().getStatus().name()
        ));
    }

    @PostMapping(value = "/resume", produces = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("@workspaceDriftAccessService.hasDriftManagePermission(authentication, #organizationId, #workspaceId)")
    public ResponseEntity<Map<String, Object>> resumeDriftDetection(
            @PathVariable("organizationId") String organizationId,
            @PathVariable("workspaceId") String workspaceId) {
        UUID orgUuid;
        UUID wsUuid;
        try {
            orgUuid = UUID.fromString(organizationId);
            wsUuid = UUID.fromString(workspaceId);
        } catch (IllegalArgumentException _) {
            return ResponseEntity.badRequest().body(Map.of(MESSAGE, "Invalid organizationId or workspaceId UUID format"));
        }

        Optional<Workspace> workspaceOptional = workspaceRepository.findByIdWithExecutionHierarchy(wsUuid);
        if (workspaceOptional.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(MESSAGE, WORKSPACE_NOT_FOUND));
        }

        Workspace workspace = workspaceOptional.get();
        if (workspace.getOrganization() == null || !orgUuid.equals(workspace.getOrganization().getId())) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(MESSAGE, WORKSPACE_NOT_FOUND));
        }

        if (workspace.isDeleted()) {
            return ResponseEntity.badRequest().body(Map.of(MESSAGE, "Workspace is deleted"));
        }

        if (workspace.getEffectiveExecutionMode() == ExecutionMode.local) {
            return ResponseEntity.badRequest()
                    .body(Map.of(MESSAGE, "Drift detection requires remote execution mode"));
        }

        workspaceRepository.resetDriftFailures(wsUuid);
        if (scheduleJobService != null
                && workspace.isDriftDetectionEnabled()
                && workspace.getDriftScheduleMode() == DriftScheduleMode.CUSTOM
                && workspace.getDriftCron() != null
                && !workspace.getDriftCron().isBlank()) {
            try {
                scheduleJobService.createWorkspaceDriftTrigger(
                        wsUuid.toString(), workspace.getDriftCron().trim(), workspace.getDriftTimezone());
            } catch (ParseException | SchedulerException e) {
                log.warn("Failed to resync custom drift trigger on resume for workspace {}: {}",
                        workspace.getName(), e.getMessage());
            }
        }
        log.info("Resumed drift detection and reset failure counter for workspace {}", workspace.getName());

        return ResponseEntity.ok(Map.of(
                "workspaceId", wsUuid.toString(),
                "driftAutoPaused", false,
                "driftConsecutiveFailures", 0
        ));
    }

    private static String driftActor(Authentication authentication) {
        if (authentication == null) {
            return "UI";
        }
        String name = authentication instanceof JwtAuthenticationToken jwt
                ? jwt.getToken().getClaimAsString("email") : authentication.getName();
        return name == null || name.isBlank() ? "UI" : name;
    }
}
