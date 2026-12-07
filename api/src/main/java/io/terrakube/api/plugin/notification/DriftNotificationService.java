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
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Enqueues and dispatches {@link NotificationEventType#DRIFT_DETECTED} alerts through the
 * transactional outbox when a workspace drift check discovers new or changed drift.
 */
@Slf4j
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
        if (job == null || workspace == null || workspace.getOrganization() == null) {
            return;
        }
        List<UUID> outboxIds = new ArrayList<>();
        try {
            List<NotificationConfiguration> configs = notificationConfigResolver.resolve(workspace);
            for (NotificationConfiguration config : configs) {
                boolean matchesDrift = config.getTriggers() != null && config.getTriggers().stream()
                        .anyMatch(trigger -> trigger.getEventType() == NotificationEventType.DRIFT_DETECTED);
                if (!matchesDrift) {
                    continue;
                }
                try {
                    String workspaceUrl = String.format("%s/organizations/%s/workspaces/%s",
                            uiUrl, workspace.getOrganization().getId(), workspace.getId());
                    String runUrl = workspaceUrl + "/runs/" + job.getId();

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
                } catch (Exception e) {
                    log.error("Failed to enqueue drift notification for workspace {} (config {}): {}",
                            workspace.getName(), config.getName(), e.getMessage(), e);
                }
            }
        } catch (Exception e) {
            log.error("Failed to resolve drift notification configs for workspace {}: {}",
                    workspace.getName(), e.getMessage(), e);
        }

        if (outboxIds.isEmpty()) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    outboxIds.forEach(notificationDispatchService::dispatchAsync);
                }
            });
        } else {
            outboxIds.forEach(notificationDispatchService::dispatchAsync);
        }
    }
}
