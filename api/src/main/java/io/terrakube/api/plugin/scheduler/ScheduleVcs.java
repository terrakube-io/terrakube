package io.terrakube.api.plugin.scheduler;

import java.util.Date;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.terrakube.api.rs.vcs.VcsType;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.SchedulerException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import io.terrakube.api.plugin.vcs.TokenService;
import io.terrakube.api.repository.GitHubAppTokenRepository;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsStatus;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import static io.terrakube.api.plugin.scheduler.ScheduleJobService.PREFIX_JOB_CONTEXT;

@AllArgsConstructor
@Component
@Getter
@Setter
@Slf4j
public class ScheduleVcs implements org.quartz.Job {

    public static final String VCS_ID = "vcsId";

    TokenService tokenService;
    VcsRepository vcsRepository;
    GitHubAppTokenRepository gitHubAppTokenRepository;
    ScheduleGitHubAppTokenService scheduleGitHubAppTokenService;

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

    @Transactional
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

        if (vcs.getStatus().equals(VcsStatus.COMPLETED)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> newTokenInformation = tokenService.refreshAccessToken(
                    vcs.getId().toString(),
                    vcs.getVcsType(),
                    vcs.getTokenExpiration(),
                    vcs.getClientId(),
                    vcs.getClientSecret(),
                    vcs.getRefreshToken(),
                    vcs.getCallback(),
                    vcs.getEndpoint());

            if (!newTokenInformation.isEmpty()) {
                Vcs tempVcs = vcsRepository.getReferenceById(vcs.getId());
                tempVcs.setAccessToken((String) newTokenInformation.get("accessToken"));
                tempVcs.setRefreshToken((String) newTokenInformation.get("refreshToken"));
                tempVcs.setTokenExpiration((Date) newTokenInformation.get("tokenExpiration"));
                vcsRepository.save(tempVcs);
            } else {
                Vcs tempVcs = vcsRepository.getReferenceById(vcs.getId());
                tempVcs.setStatus(VcsStatus.ERROR);
                vcsRepository.save(tempVcs);
                log.warn("VCS connection {} marked ERROR after failed token refresh", vcs.getId());
            }
        }
    }
}
