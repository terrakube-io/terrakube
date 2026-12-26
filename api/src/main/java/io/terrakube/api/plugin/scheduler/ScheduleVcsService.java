package io.terrakube.api.plugin.scheduler;

import org.quartz.Job;
import org.quartz.SchedulerException;
import org.springframework.stereotype.Service;

import lombok.Getter;

@Getter
@Service
public class ScheduleVcsService extends ScheduleServiceBase {
    static final String PREFIX = "TerrakubeV2_Vcs_";
    private final String jobPrefix = PREFIX;
    private final Class<? extends Job> jobClass = ScheduleVcs.class;
    private final String jobType = "Vcs";
    private final String jobDataKey = "vcsId";

    public boolean globalActive() throws SchedulerException {
        return OAuthRecoveryScheduler.active(scheduler);
    }
}
