package io.terrakube.api.plugin.notification;

import io.terrakube.api.plugin.notification.payload.DriftNotificationSummary;
import io.terrakube.api.plugin.notification.payload.NotificationContext;
import io.terrakube.api.plugin.notification.payload.NotificationPayloadRenderer;
import io.terrakube.api.repository.NotificationOutboxRepository;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.notification.NotificationConfiguration;
import io.terrakube.api.rs.notification.NotificationEventType;
import io.terrakube.api.rs.notification.NotificationOutbox;
import io.terrakube.api.rs.notification.NotificationOutboxStatus;
import io.terrakube.api.rs.workspace.Workspace;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Enqueues and dispatches {@link NotificationEventType#DRIFT_DETECTED} alerts through the
 * transactional outbox when a workspace drift check discovers new or increasing drift.
 */
@Service
public class DriftNotificationService {

    private final NotificationConfigResolver notificationConfigResolver;
    private final NotificationPayloadRenderer notificationPayloadRenderer;
    private final NotificationOutboxRepository notificationOutboxRepository;
    private final NotificationDispatchService notificationDispatchService;
    private final String uiUrl;

    public DriftNotificationService(
            NotificationConfigResolver notificationConfigResolver,
            NotificationPayloadRenderer notificationPayloadRenderer,
            NotificationOutboxRepository notificationOutboxRepository,
            NotificationDispatchService notificationDispatchService,
            @Value("${io.terrakube.ui.url:}") String uiUrl) {
        this.notificationConfigResolver = notificationConfigResolver;
        this.notificationPayloadRenderer = notificationPayloadRenderer;
        this.notificationOutboxRepository = notificationOutboxRepository;
        this.notificationDispatchService = notificationDispatchService;
        this.uiUrl = uiUrl;
    }

    public void notifyDriftDetected(Job job, Workspace workspace, DriftNotificationSummary summary) {
        if (summary == null || job == null || workspace == null || workspace.getOrganization() == null) {
            return;
        }
        List<UUID> outboxIds = new ArrayList<>();
        List<NotificationConfiguration> configs = notificationConfigResolver.resolve(workspace);
        String workspaceUrl = JobNotificationTrigger.workspaceUrl(uiUrl, workspace);
        String runUrl = JobNotificationTrigger.runUrl(workspaceUrl, job.getId());

        for (NotificationConfiguration config : configs) {
            boolean matchesDrift = config.getTriggers() != null && config.getTriggers().stream()
                    .anyMatch(trigger -> trigger.getEventType() == NotificationEventType.DRIFT_DETECTED);
            // Drift checks run inline TCL without a templateReference, so template filters apply only to job-status triggers.
            if (!matchesDrift) {
                continue;
            }

            NotificationContext context = new NotificationContext(
                    workspace.getOrganization().getName(),
                    workspace.getName(),
                    job.getId(),
                    job.getStatus(),
                    runUrl,
                    job.getCommitId(),
                    null,
                    config.getName(),
                    workspaceUrl,
                    config.getMessageStyle(),
                    null,
                    summary
            );

            String payload = notificationPayloadRenderer.render(config.getChannelType(), context);

            NotificationOutbox outbox = new NotificationOutbox();
            outbox.setId(UUID.randomUUID());
            outbox.setJob(job);
            outbox.setConfiguration(config);
            outbox.setPayload(payload);
            outbox.setStatus(NotificationOutboxStatus.PENDING);
            outbox.setEventType(NotificationEventType.DRIFT_DETECTED);
            outbox.setJobStatus(job.getStatus());
            notificationOutboxRepository.save(outbox);
            outboxIds.add(outbox.getId());
        }

        JobNotificationTrigger.dispatchAfterCommit(notificationDispatchService, outboxIds);
    }
}
