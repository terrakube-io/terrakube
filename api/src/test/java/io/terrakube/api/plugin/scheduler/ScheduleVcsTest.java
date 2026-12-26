package io.terrakube.api.plugin.scheduler;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.mockito.junit.jupiter.MockitoExtension;

import io.terrakube.api.plugin.vcs.OAuthRecovery;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsStatus;
import io.terrakube.api.rs.vcs.VcsType;

@ExtendWith(MockitoExtension.class)
class ScheduleVcsTest {

    OAuthRecovery recovery;
    VcsRepository vcsRepository;

    @BeforeEach
    void setup() {
        recovery = mock(OAuthRecovery.class);
        vcsRepository = mock(VcsRepository.class);
    }

    @Test
    void delegatesToSharedRecovery() throws Exception {
        for (VcsStatus status : List.of(VcsStatus.COMPLETED, VcsStatus.ERROR, VcsStatus.PENDING)) {
            UUID id = UUID.randomUUID();
            doReturn(Optional.of(vcs(id, status))).when(vcsRepository).findById(id);
            var context = jobExecutionContext(id);
            doReturn(mock(Scheduler.class)).when(context).getScheduler();
            subject().execute(context);
            verify(recovery).refresh(id, "legacy");
        }
    }

    @Test
    void aJobKeyedByACallbackIdIsDeletedWhenNoConnectionHasIt() throws Exception {
        JobExecutionContext context = jobExecutionContext("gone-callback");
        Scheduler scheduler = mock(Scheduler.class);
        JobKey key = JobKey.jobKey("TerrakubeV2_Vcs_gone-callback");
        JobDetail jobDetail = context.getJobDetail();
        doReturn(scheduler).when(context).getScheduler();
        doReturn(key).when(jobDetail).getKey();
        doReturn(List.of()).when(vcsRepository).findAllByCallback("gone-callback");

        subject().execute(context);

        verify(scheduler).deleteJob(key);
        verifyNoInteractions(recovery);
    }

    @Test
    void aCallbackIdSharedByTwoConnectionsRefreshesNeither() throws Exception {
        doReturn(List.of(vcs(UUID.randomUUID(), VcsStatus.COMPLETED), vcs(UUID.randomUUID(), VcsStatus.COMPLETED)))
                .when(vcsRepository).findAllByCallback("shared-callback");

        subject().execute(jobExecutionContext("shared-callback"));

        verifyNoInteractions(recovery);
        verify(vcsRepository, never()).save(any());
    }

    private ScheduleVcs subject() {
        return new ScheduleVcs(recovery, vcsRepository);
    }

    private Vcs vcs(UUID id, VcsStatus status) {
        Vcs vcs = new Vcs();
        vcs.setId(id);
        vcs.setVcsType(VcsType.GITLAB);
        vcs.setStatus(status);
        vcs.setClientId("client-id");
        vcs.setClientSecret("client-secret");
        vcs.setRefreshToken("refresh-token");
        vcs.setCallback("callback");
        vcs.setEndpoint("https://gitlab.example.com");
        vcs.setTokenExpiration(new Date(System.currentTimeMillis() - 1_000));
        return vcs;
    }

    private JobExecutionContext jobExecutionContext(UUID vcsId) {
        return jobExecutionContext(vcsId.toString());
    }

    private JobExecutionContext jobExecutionContext(String vcsId) {
        JobDataMap jobDataMap = new JobDataMap();
        jobDataMap.put(ScheduleVcs.VCS_ID, vcsId);

        JobDetail jobDetail = mock(JobDetail.class);
        doReturn(jobDataMap).when(jobDetail).getJobDataMap();

        JobExecutionContext jobExecutionContext = mock(JobExecutionContext.class);
        doReturn(jobDetail).when(jobExecutionContext).getJobDetail();
        return jobExecutionContext;
    }
}
