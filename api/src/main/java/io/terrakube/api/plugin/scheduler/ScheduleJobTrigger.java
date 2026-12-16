package io.terrakube.api.plugin.scheduler;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import io.terrakube.api.plugin.notification.JobNotificationTrigger;
import io.terrakube.api.plugin.execution.JobCreationWriter;
import io.terrakube.api.repository.ScheduleRepository;
import io.terrakube.api.repository.TemplateRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.JobVia;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.workspace.schedule.Schedule;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.SchedulerException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.text.ParseException;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

@AllArgsConstructor
@Component
@Getter
@Setter
@Slf4j
public class ScheduleJobTrigger implements org.quartz.Job {

    public static final String TRIGGER_ID = "triggerId";
    public static final String TRIGGER_TCL = "triggerTcl";

    ScheduleRepository scheduleRepository;
    JobCreationWriter jobCreationWriter;
    TemplateRepository templateRepository;
    ScheduleJobService scheduleJobService;
    // See ScheduleJob's field of the same name/type: this job's status-setting save() also
    // bypasses Elide, so JobNotificationHook never fires for it either.
    JobNotificationTrigger jobNotificationTrigger;

    @Transactional
    @Override
    public void execute(JobExecutionContext jobExecutionContext) throws JobExecutionException {
        String triggerId = jobExecutionContext.getJobDetail().getJobDataMap().getString(TRIGGER_ID);
        Schedule schedule = scheduleRepository.getReferenceById(UUID.fromString(triggerId));

        if (!schedule.getWorkspace().isLocked()) {
            log.info("Creating new job for triggerId: {}", triggerId);
            Job job = new Job();
            job.setRefresh(true);
            job.setRefreshOnly(false);
            job.setWorkspace(schedule.getWorkspace());
            job.setOrganization(schedule.getWorkspace().getOrganization());
            if (schedule.getTemplateReference() != null) {
                Optional<Template> templateOpt = templateRepository.findById(UUID.fromString(schedule.getTemplateReference()));
                UUID workspaceOrgId = schedule.getWorkspace() != null && schedule.getWorkspace().getOrganization() != null
                        ? schedule.getWorkspace().getOrganization().getId()
                        : null;
                if (templateOpt.isEmpty() || templateOpt.get().getOrganization() == null
                        || workspaceOrgId == null
                        || !templateOpt.get().getOrganization().getId().equals(workspaceOrgId)) {
                    log.error("Rejecting scheduled job: template {} does not belong to workspace organization {}",
                            schedule.getTemplateReference(), workspaceOrgId);
                    return;
                }
                Template template = templateOpt.get();
                job.setTcl(template.getTcl());
                job.setTemplateReference(schedule.getTemplateReference());
            } else {
                job.setTcl(schedule.getTcl());
            }
            job.setStatus(JobStatus.pending);
            job.setCreatedBy("serviceAccount");
            job.setUpdatedBy("serviceAccount");
            job.setVia(JobVia.SCHEDULE.getValue());
            Date triggerDate = new Date(System.currentTimeMillis());
            job.setCreatedDate(triggerDate);
            job.setUpdatedDate(triggerDate);

            job = jobCreationWriter.create(job);
            jobNotificationTrigger.notifyStatusChanged(job);
            log.info("New jobId: {}", job.getId());
            try {
                log.info("Creating Job Context: {}", job.getId());
                scheduleJobService.createJobContext(job);
            } catch (ParseException e) {
                log.error(e.getMessage());
            } catch (SchedulerException e) {
                log.error(e.getMessage());
            }
        } else {
            log.warn("Workspace {} {} is locked, new jobs can not be created until the lock is released", schedule.getWorkspace().getId(), schedule.getWorkspace().getName());
        }
    }

}
