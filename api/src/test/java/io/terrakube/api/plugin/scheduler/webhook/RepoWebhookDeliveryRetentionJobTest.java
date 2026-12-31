package io.terrakube.api.plugin.scheduler.webhook;

import io.terrakube.api.plugin.vcs.WebhookProperties;
import java.util.Date;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quartz.JobExecutionContext;

import io.terrakube.api.plugin.vcs.RepoWebhookDeliveryTransactions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class RepoWebhookDeliveryRetentionJobTest {

    @Mock
    RepoWebhookDeliveryTransactions repoWebhookDeliveryTransactions;

    @Test
    void redactionCutoffIsRetentionDaysBeforeNow() throws Exception {
        WebhookProperties webhookProperties = new WebhookProperties();
        webhookProperties.getDelivery().setRetentionDays(30);
        RepoWebhookDeliveryRetentionJob subject = new RepoWebhookDeliveryRetentionJob(repoWebhookDeliveryTransactions, webhookProperties);

        long before = System.currentTimeMillis();
        subject.execute(Mockito.mock(JobExecutionContext.class));
        long after = System.currentTimeMillis();

        ArgumentCaptor<Date> cutoffCaptor = ArgumentCaptor.forClass(Date.class);
        verify(repoWebhookDeliveryTransactions).redactTerminalRowsOlderThan(cutoffCaptor.capture());

        long expectedMin = before - (30L * 24 * 60 * 60 * 1000);
        long expectedMax = after - (30L * 24 * 60 * 60 * 1000);
        assertThat(cutoffCaptor.getValue().getTime()).isBetween(expectedMin, expectedMax);
    }
}
