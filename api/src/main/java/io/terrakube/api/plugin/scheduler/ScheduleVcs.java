package io.terrakube.api.plugin.scheduler;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.terrakube.api.rs.vcs.VcsType;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.SchedulerException;
import org.springframework.stereotype.Component;
import io.terrakube.api.plugin.vcs.OAuthRecovery;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;


@AllArgsConstructor
@Component
@Getter
@Setter
@Slf4j
public class ScheduleVcs implements org.quartz.Job {

    public static final String VCS_ID = "vcsId";

    OAuthRecovery recovery;
    VcsRepository vcsRepository;

    private static void deleteJob(JobExecutionContext jobExecutionContext) {
        try {
            jobExecutionContext.getScheduler().deleteJob(jobExecutionContext.getJobDetail().getKey());
        } catch (SchedulerException e) {
            log.error(e.getMessage());
        }
    }

    private Optional<Vcs> findById(String vcsId) {
        try {
            return vcsRepository.findById(UUID.fromString(vcsId));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    @Override
    public void execute(JobExecutionContext jobExecutionContext) throws JobExecutionException {
        String vcsId = jobExecutionContext.getJobDetail().getJobDataMap().getString(VCS_ID);
        Vcs vcs = null;
        Optional<Vcs> search = findById(vcsId);
        if (search.isPresent()) {
            log.info("VCS connection found using Id");
            vcs = search.get();
        } else {
            // Older jobs are keyed by the custom callback id, which is not unique: refresh only when it names one
            // connection, rather than refreshing the wrong one.
            List<Vcs> byCallback = vcsRepository.findAllByCallback(vcsId);
            if (byCallback.isEmpty()) {
                log.warn("VCS Job Id {} names no connection any more, deleting it", vcsId);
                deleteJob(jobExecutionContext);
                return;
            }
            if (byCallback.size() > 1) {
                log.warn("VCS Job Id {} matches {} connections by callback id, nothing to refresh", vcsId,
                        byCallback.size());
                return;
            }
            vcs = byCallback.get(0);
            log.info("VCS found with custom callback");
        }

        // Special case Azure Managed Identity does not require refreshing the token, if anything exists here, we could be safely deleted is no longer need it
        if (vcs.getVcsType().equals(VcsType.AZURE_SP_MI)) {
            try {
                jobExecutionContext.getScheduler().deleteJob(new JobKey("TerrakubeV2_Vcs_" + vcs.getId()));
                return;
            } catch (SchedulerException e) {
                log.error(e.getMessage());
            }
        }

        // Keep the original cadence while 2.34 replicas can still acquire these triggers.
        try {
            if (OAuthRecoveryScheduler.active(jobExecutionContext.getScheduler())) {
                if (jobExecutionContext.getJobDetail().getKey().getName().startsWith(ScheduleVcsService.PREFIX)) {
                    deleteJob(jobExecutionContext);
                }
                return;
            }
        } catch (SchedulerException e) {
            throw new JobExecutionException(e);
        }
        recovery.refresh(vcs.getId(), "legacy");
    }
}
