package io.terrakube.api.plugin.scheduler.job.tcl;

import io.terrakube.api.plugin.scheduler.job.tcl.model.FlowType;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;

import java.util.Comparator;
import java.util.List;

public final class CompletedStateFlow {
    private CompletedStateFlow() {}

    public static FlowType last(TclService tclService, Job job, List<Step> steps) {
        if (job.getTcl() == null || job.getTcl().isBlank()) {
            return null;
        }
        FlowType lastStateFlow = null;
        boolean pendingPlanDestroy = false;
        List<Step> orderedSteps = steps.stream()
                .sorted(Comparator.comparingInt(Step::getStepNumber))
                .toList();
        for (Step step : orderedSteps) {
            if (step.getStatus() != JobStatus.completed) {
                continue;
            }
            String flowType = tclService.getFlowTypeForStep(job, step.getStepNumber());
            if (FlowType.terraformPlanDestroy.name().equals(flowType)) {
                pendingPlanDestroy = true;
            } else if (FlowType.terraformPlan.name().equals(flowType)) {
                pendingPlanDestroy = false;
            } else if (FlowType.terraformDestroy.name().equals(flowType)) {
                lastStateFlow = FlowType.terraformDestroy;
                pendingPlanDestroy = false;
            } else if (FlowType.terraformApply.name().equals(flowType)) {
                lastStateFlow = pendingPlanDestroy ? FlowType.terraformDestroy : FlowType.terraformApply;
                pendingPlanDestroy = false;
            }
        }
        return lastStateFlow;
    }
}
