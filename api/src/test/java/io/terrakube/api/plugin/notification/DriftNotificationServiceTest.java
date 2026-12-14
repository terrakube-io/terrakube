package io.terrakube.api.plugin.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.notification.payload.DriftNotificationSummary;
import io.terrakube.api.plugin.notification.payload.NotificationPayloadRenderer;
import io.terrakube.api.plugin.notification.payload.SlackPayloadBuilder;
import io.terrakube.api.plugin.notification.payload.TeamsPayloadBuilder;
import io.terrakube.api.plugin.notification.payload.WebhookPayloadBuilder;
import io.terrakube.api.repository.NotificationOutboxRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.notification.NotificationChannelType;
import io.terrakube.api.rs.notification.NotificationConfiguration;
import io.terrakube.api.rs.notification.NotificationEventType;
import io.terrakube.api.rs.notification.NotificationMessageStyle;
import io.terrakube.api.rs.notification.NotificationOutbox;
import io.terrakube.api.rs.notification.NotificationOutboxStatus;
import io.terrakube.api.rs.notification.NotificationTrigger;
import io.terrakube.api.rs.workspace.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DriftNotificationServiceTest {

    private NotificationConfigResolver configResolver;
    private NotificationOutboxRepository outboxRepository;
    private NotificationDispatchService dispatchService;
    private ObjectMapper objectMapper;
    private DriftNotificationService service;
    private Organization org;
    private Workspace workspace;
    private Job job;

    @BeforeEach
    void setUp() {
        configResolver = Mockito.mock(NotificationConfigResolver.class);
        outboxRepository = Mockito.mock(NotificationOutboxRepository.class);
        dispatchService = Mockito.mock(NotificationDispatchService.class);
        objectMapper = new ObjectMapper();
        NotificationPayloadRenderer renderer = new NotificationPayloadRenderer(List.of(
                new SlackPayloadBuilder(objectMapper),
                new TeamsPayloadBuilder(objectMapper),
                new WebhookPayloadBuilder(objectMapper)
        ));
        service = new DriftNotificationService(
                configResolver, renderer, outboxRepository, dispatchService, "https://terrakube.example");

        org = new Organization();
        org.setId(UUID.randomUUID());
        org.setName("acme");

        workspace = new Workspace();
        workspace.setId(UUID.randomUUID());
        workspace.setName("prod-vpc");
        workspace.setOrganization(org);

        job = new Job();
        job.setId(42);
        job.setStatus(JobStatus.completed);
        job.setOrganization(org);
        job.setWorkspace(workspace);
    }

    private NotificationConfiguration config(NotificationChannelType channel, NotificationEventType eventType) {
        NotificationConfiguration config = new NotificationConfiguration();
        config.setId(UUID.randomUUID());
        config.setName(channel.name() + "-config");
        config.setChannelType(channel);
        config.setMessageStyle(NotificationMessageStyle.DETAILED);
        NotificationTrigger trigger = new NotificationTrigger();
        trigger.setEventType(eventType);
        if (eventType == NotificationEventType.JOB_STATUS) {
            trigger.setJobStatus(JobStatus.completed);
        }
        config.setTriggers(List.of(trigger));
        return config;
    }

    @Test
    void enqueuesAndDispatchesSlackTeamsAndWebhookPayloadsForDriftDetectedConfigsOnly() throws Exception {
        NotificationConfiguration slackConfig = config(NotificationChannelType.SLACK, NotificationEventType.DRIFT_DETECTED);
        NotificationConfiguration teamsConfig = config(NotificationChannelType.TEAMS, NotificationEventType.DRIFT_DETECTED);
        NotificationConfiguration webhookConfig = config(NotificationChannelType.WEBHOOK, NotificationEventType.DRIFT_DETECTED);
        NotificationConfiguration jobStatusOnly = config(NotificationChannelType.SLACK, NotificationEventType.JOB_STATUS);

        when(configResolver.resolve(workspace)).thenReturn(List.of(slackConfig, teamsConfig, webhookConfig, jobStatusOnly));

        DriftNotificationSummary summary = new DriftNotificationSummary(1, 2, 0, new Date(1_700_000_000_000L));
        service.notifyDriftDetected(job, workspace, summary);

        ArgumentCaptor<NotificationOutbox> captor = ArgumentCaptor.forClass(NotificationOutbox.class);
        verify(outboxRepository, times(3)).save(captor.capture());
        verify(dispatchService, times(3)).dispatchAsync(any(UUID.class));

        List<NotificationOutbox> saved = captor.getAllValues();
        assertThat(saved).allMatch(row -> row.getEventType() == NotificationEventType.DRIFT_DETECTED);

        JsonNode slackJson = objectMapper.readTree(saved.get(0).getPayload());
        assertThat(slackJson.toString()).contains("Drift Detected").contains("+1 to add, ~2 to change, -0 to destroy");

        JsonNode teamsJson = objectMapper.readTree(saved.get(1).getPayload());
        assertThat(teamsJson.toString()).contains("Drift Detected").contains("+1 to add, ~2 to change, -0 to destroy");

        JsonNode webhookJson = objectMapper.readTree(saved.get(2).getPayload());
        assertThat(webhookJson.path("event").asText()).isEqualTo("drift_detected");
        assertThat(webhookJson.path("drift").path("add").asInt()).isEqualTo(1);
        assertThat(webhookJson.path("drift").path("change").asInt()).isEqualTo(2);
        assertThat(webhookJson.path("drift").path("destroy").asInt()).isEqualTo(0);
    }

    @Test
    void outboxTransactionsNeverSkipsDriftDetectedEventOnStatusMismatch() {
        NotificationOutbox outbox = new NotificationOutbox();
        outbox.setId(UUID.randomUUID());
        outbox.setEventType(NotificationEventType.DRIFT_DETECTED);
        outbox.setJobStatus(JobStatus.completed);
        job.setStatus(JobStatus.running);
        outbox.setJob(job);
        outbox.setConfiguration(config(NotificationChannelType.WEBHOOK, NotificationEventType.DRIFT_DETECTED));
        outbox.setPayload("{}");
        outbox.setAttemptCount(1);
        outbox.setLastAttemptAt(new Date());

        when(outboxRepository.claimForDelivery(
                eq(outbox.getId()),
                eq(NotificationOutboxStatus.PENDING),
                eq(NotificationOutboxStatus.SENDING),
                any(Date.class))).thenReturn(1);
        when(outboxRepository.findById(outbox.getId())).thenReturn(Optional.of(outbox));

        NotificationOutboxTransactions tx = new NotificationOutboxTransactions(outboxRepository);
        ClaimedOutbox claimed = tx.claim(outbox.getId());

        assertThat(claimed).isNotNull();
        assertThat(claimed.eventType()).isEqualTo(NotificationEventType.DRIFT_DETECTED);
        verify(outboxRepository, never()).recordDeliveryResult(
                any(), any(), any(), eq(NotificationOutboxStatus.SKIPPED), any(), any(), any());
    }

    @Test
    void respectsConfigurationTemplateScopeAndPropagatesPersistenceFailures() {
        UUID matchingTemplateId = UUID.randomUUID();
        UUID otherTemplateId = UUID.randomUUID();
        io.terrakube.api.rs.template.Template matchingTpl = new io.terrakube.api.rs.template.Template();
        matchingTpl.setId(matchingTemplateId);
        io.terrakube.api.rs.template.Template otherTpl = new io.terrakube.api.rs.template.Template();
        otherTpl.setId(otherTemplateId);

        NotificationConfiguration matchingConfig = config(NotificationChannelType.SLACK, NotificationEventType.DRIFT_DETECTED);
        matchingConfig.setTemplates(List.of(matchingTpl));
        NotificationConfiguration excludedConfig = config(NotificationChannelType.WEBHOOK, NotificationEventType.DRIFT_DETECTED);
        excludedConfig.setTemplates(List.of(otherTpl));

        job.setTemplateReference(matchingTemplateId.toString());
        when(configResolver.resolve(workspace)).thenReturn(List.of(matchingConfig, excludedConfig));

        DriftNotificationSummary summary = new DriftNotificationSummary(1, 0, 0, new Date());
        service.notifyDriftDetected(job, workspace, summary);

        verify(outboxRepository, times(1)).save(any(NotificationOutbox.class));

        Mockito.doThrow(new RuntimeException("db failure")).when(outboxRepository).save(any());
        assertThatThrownBy(() -> service.notifyDriftDetected(job, workspace, summary))
                .isInstanceOf(RuntimeException.class);
    }
}
