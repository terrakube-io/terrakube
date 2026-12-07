package io.terrakube.api.plugin.execution;

import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.OrganizationRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.job.Job;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class JobCreationWriter {
    private final OrganizationRepository organizationRepository;
    private final JobRepository jobRepository;
    private final WorkspaceRepository workspaceRepository;

    @Transactional
    public Job create(Job job) {
        lock(job);
        return jobRepository.save(job);
    }

    @Transactional
    public Job createPrApply(Job job, String lockDescription) {
        lock(job);
        Job saved = jobRepository.save(job);
        if (workspaceRepository.updateLockState(job.getWorkspace().getId(), true, lockDescription) != 1) {
            throw new IllegalStateException("Could not lock the workspace for the PR apply job");
        }
        job.getWorkspace().setLocked(true);
        job.getWorkspace().setLockDescription(lockDescription);
        return saved;
    }

    @Transactional
    public Job activate(Job job) {
        lock(job);
        return jobRepository.save(job);
    }

    public void lock(Job job) {
        if (job.getWorkspace() == null || job.getWorkspace().getOrganization() == null
                || job.getWorkspace().getOrganization().getId() == null) {
            throw new IllegalArgumentException("A job must have a workspace in an organization");
        }
        if (job.getOrganization() == null
                || !job.getWorkspace().getOrganization().getId().equals(job.getOrganization().getId())) {
            throw new IllegalArgumentException("The job and workspace must belong to the same organization");
        }
        organizationRepository.lockForJobCreation(job.getWorkspace().getOrganization().getId())
                .orElseThrow(() -> new IllegalArgumentException("The job organization does not exist"));
        var currentOrganizationId = workspaceRepository.lockOrganizationId(job.getWorkspace().getId())
                .orElseThrow(() -> new IllegalArgumentException("The job workspace does not exist"));
        if (!currentOrganizationId.equals(job.getOrganization().getId())) {
            throw new IllegalStateException("The workspace changed organization while the job was being created");
        }
    }
}
