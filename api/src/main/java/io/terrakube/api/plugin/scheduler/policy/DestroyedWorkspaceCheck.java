package io.terrakube.api.plugin.scheduler.policy;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.scheduler.job.tcl.CompletedStateFlow;
import io.terrakube.api.plugin.scheduler.job.tcl.TclService;
import io.terrakube.api.plugin.scheduler.job.tcl.model.FlowType;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.workspace.Workspace;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
class DestroyedWorkspaceCheck {
    private final StepRepository steps;
    private final TclService tcl;
    private final StorageTypeService storage;
    private final ObjectMapper mapper;

    boolean isEmptyAfterDestroy(Workspace workspace, Job completed) {
        try {
            // A manual reevaluation may now be the latest job, still referencing the destroy plan.
            if (completed.getEvaluationSourceStep() != null) {
                var source = steps.findById(UUID.fromString(completed.getEvaluationSourceStep())).orElseThrow();
                completed = source.getJob();
                if (completed.getStatus() != JobStatus.completed || source.getStatus() != JobStatus.completed
                        || !workspace.getId().equals(completed.getWorkspace().getId())
                        || !workspace.getOrganization().getId().equals(completed.getOrganization().getId())) return false;
            }
            if (CompletedStateFlow.last(tcl, completed, steps.findByJobId(completed.getId()))
                    != FlowType.terraformDestroy) return false;
            byte[] state = storage.getCurrentTerraformState(workspace.getOrganization().getId().toString(),
                    workspace.getId().toString());
            if (state != null && state.length > 0) {
                var root = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(state);
                var resources = root.path("resources");
                if (root.path("version").isIntegralNumber() && resources.isArray()) return resources.isEmpty();
            }
            log.warn("Missing or incomplete state for workspace {}, retaining policy evaluation", workspace.getId());
        } catch (Exception failure) {
            // Never log state contents or suppress evaluation when state is unavailable.
            log.warn("Cannot confirm empty state for workspace {} ({}), retaining policy evaluation",
                    workspace.getId(), failure.getClass().getSimpleName());
        }
        return false;
    }
}
