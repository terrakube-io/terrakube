package io.terrakube.api;

import io.terrakube.api.plugin.logs.LogsProperties;
import io.terrakube.api.plugin.notification.NotificationProperties;
import io.terrakube.api.plugin.policy.PolicyProperties;
import io.terrakube.api.plugin.token.TokenProperties;
import io.terrakube.api.plugin.token.dynamic.DynamicCredentialsProperties;
import io.terrakube.api.plugin.vcs.WebhookProperties;
import io.terrakube.common.ssh.SshHostKeyProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigurationPropertiesBindingTest {

    // Required by TokenProperties: without them no context starts.
    private static final String[] REQUIRED_TOKEN_SETTINGS = {
            "io.terrakube.token.pat=cGF0LXNlY3JldA==",
            "io.terrakube.token.internal=aW50ZXJuYWwtc2VjcmV0",
            "io.terrakube.token.issuer-uri=https://dex.example.com",
            "io.terrakube.token.client-id=terrakube"
    };

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class)
            .withPropertyValues(REQUIRED_TOKEN_SETTINGS);

    @Test
    void bindsDynamicCredentialsProperties() {
        runner.withPropertyValues(
                        "io.terrakube.dynamic.credentials.hostname=oidc.example.com",
                        "io.terrakube.dynamic.credentials.kid=kid-123",
                        "io.terrakube.dynamic.credentials.ttl=45",
                        "io.terrakube.dynamic.credentials.signing-provider=aws-kms",
                        "io.terrakube.dynamic.credentials.kms-key-arn=arn:aws:kms:us-east-1:123:key/abc",
                        "io.terrakube.dynamic.credentials.vault.connect-timeout-seconds=7",
                        "io.terrakube.dynamic.credentials.vault.read-timeout-seconds=12",
                        "io.terrakube.dynamic.credentials.vault.deadline-seconds=25",
                        "io.terrakube.dynamic.credentials.vault.total-deadline-seconds=50",
                        "io.terrakube.dynamic.credentials.run-phase.enabled=false",
                        "io.terrakube.dynamic.credentials.project-in-subject.enabled=true",
                        "io.terrakube.dynamic.credentials.project-only-subject.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    DynamicCredentialsProperties dc = ctx.getBean(DynamicCredentialsProperties.class);
                    assertThat(dc.getHostname()).isEqualTo("oidc.example.com");
                    assertThat(dc.getKid()).isEqualTo("kid-123");
                    assertThat(dc.getTtl()).isEqualTo(45);
                    assertThat(dc.getSigningProvider()).isEqualTo("aws-kms");
                    assertThat(dc.getKmsKeyArn()).isEqualTo("arn:aws:kms:us-east-1:123:key/abc");
                    assertThat(dc.getVault().getConnectTimeoutSeconds()).isEqualTo(7);
                    assertThat(dc.getVault().getReadTimeoutSeconds()).isEqualTo(12);
                    assertThat(dc.getVault().getDeadlineSeconds()).isEqualTo(25);
                    assertThat(dc.getVault().getTotalDeadlineSeconds()).isEqualTo(50);
                    assertThat(dc.getRunPhase().isEnabled()).isFalse();
                    assertThat(dc.getProjectInSubject().isEnabled()).isTrue();
                    assertThat(dc.getProjectOnlySubject().isEnabled()).isTrue();
                });
    }

    @Test
    void bindsWebhookProperties() {
        runner.withPropertyValues(
                        "io.terrakube.webhook.dispatch.executor.corePoolSize=12",
                        "io.terrakube.webhook.dispatch.executor.maxPoolSize=24",
                        "io.terrakube.webhook.dispatch.executor.queueCapacity=300",
                        "io.terrakube.webhook.dispatch.http.connectTimeoutSeconds=8",
                        "io.terrakube.webhook.dispatch.http.responseTimeoutSeconds=45",
                        "io.terrakube.webhook.dispatch.http.connectionRequestTimeoutSeconds=4",
                        "io.terrakube.webhook.workspace-fanout.concurrency=6",
                        "io.terrakube.webhook.workspace-fanout.queue-capacity=250",
                        "io.terrakube.webhook.poller.batchSize=150",
                        "io.terrakube.webhook.poller.stuckProcessingThresholdMinutes=10",
                        "io.terrakube.webhook.delivery.retentionDays=14",
                        "io.terrakube.webhook.orphan-sweep.cron=0 15 * * * ?",
                        "io.terrakube.webhook.max-payload-bytes=2097152",
                        "io.terrakube.webhook.insecure-ssl=0")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    WebhookProperties wh = ctx.getBean(WebhookProperties.class);
                    assertThat(wh.getDispatch().getExecutor().getCorePoolSize()).isEqualTo(12);
                    assertThat(wh.getDispatch().getExecutor().getMaxPoolSize()).isEqualTo(24);
                    assertThat(wh.getDispatch().getExecutor().getQueueCapacity()).isEqualTo(300);
                    assertThat(wh.getDispatch().getHttp().getConnectTimeoutSeconds()).isEqualTo(8);
                    assertThat(wh.getDispatch().getHttp().getResponseTimeoutSeconds()).isEqualTo(45);
                    assertThat(wh.getDispatch().getHttp().getConnectionRequestTimeoutSeconds()).isEqualTo(4);
                    assertThat(wh.getWorkspaceFanout().getConcurrency()).isEqualTo(6);
                    assertThat(wh.getWorkspaceFanout().getQueueCapacity()).isEqualTo(250);
                    assertThat(wh.getPoller().getBatchSize()).isEqualTo(150);
                    assertThat(wh.getPoller().getStuckProcessingThresholdMinutes()).isEqualTo(10);
                    assertThat(wh.getDelivery().getRetentionDays()).isEqualTo(14);
                    assertThat(wh.getOrphanSweep().getCron()).isEqualTo("0 15 * * * ?");
                    assertThat(wh.getMaxPayloadBytes()).isEqualTo(2097152);
                    assertThat(wh.getInsecureSsl()).isEqualTo("0");
                });
    }

    @ParameterizedTest
    @ValueSource(ints = {0, WebhookProperties.HARD_MAX_PAYLOAD_BYTES + 1})
    void rejectsUnsafeWebhookPayloadLimits(int maxPayloadBytes) {
        runner.withPropertyValues("io.terrakube.webhook.max-payload-bytes=" + maxPayloadBytes)
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void webhookInsecureSslDefaultsToVerifiedTls() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(WebhookProperties.class).getInsecureSsl()).isEqualTo("0");
        });
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void webhookInsecureSslOneWarnsAtStartup(CapturedOutput output) {
        runner.withPropertyValues("io.terrakube.webhook.insecure-ssl=1")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(WebhookProperties.class).getInsecureSsl()).isEqualTo("1");
                });
        assertThat(output).contains("io.terrakube.webhook.insecure-ssl=1");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void webhookInsecureSslZeroDoesNotWarnAtStartup(CapturedOutput output) {
        runner.run(ctx -> assertThat(ctx).hasNotFailed());
        assertThat(output).doesNotContain("io.terrakube.webhook.insecure-ssl=1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "true", ""})
    void startupFailsWhenWebhookInsecureSslIsNotZeroOrOne(String value) {
        runner.withPropertyValues("io.terrakube.webhook.insecure-ssl=" + value)
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void bindsNotificationProperties() {
        runner.withPropertyValues(
                        "io.terrakube.notification.recoverableStatusGraceSeconds=60",
                        "io.terrakube.notification.dispatch.executor.corePoolSize=8",
                        "io.terrakube.notification.dispatch.executor.maxPoolSize=16",
                        "io.terrakube.notification.dispatch.executor.queueCapacity=120",
                        "io.terrakube.notification.poller.batchSize=100",
                        "io.terrakube.notification.poller.stuckSendingThresholdMinutes=7",
                        "io.terrakube.notification.outbox.retentionDays=45",
                        "io.terrakube.notification.ssrf.blockPrivateNetworks=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    NotificationProperties notif = ctx.getBean(NotificationProperties.class);
                    assertThat(notif.getRecoverableStatusGraceSeconds()).isEqualTo(60);
                    assertThat(notif.getDispatch().getExecutor().getCorePoolSize()).isEqualTo(8);
                    assertThat(notif.getDispatch().getExecutor().getMaxPoolSize()).isEqualTo(16);
                    assertThat(notif.getDispatch().getExecutor().getQueueCapacity()).isEqualTo(120);
                    assertThat(notif.getPoller().getBatchSize()).isEqualTo(100);
                    assertThat(notif.getPoller().getStuckSendingThresholdMinutes()).isEqualTo(7);
                    assertThat(notif.getOutbox().getRetentionDays()).isEqualTo(45);
                    assertThat(notif.getSsrf().isBlockPrivateNetworks()).isFalse();
                });
    }

    @Test
    void bindsPolicyAndLogsProperties() {
        runner.withPropertyValues(
                        "io.terrakube.policy.drift.cron=0 0 3 * * ?",
                        "io.terrakube.policy.drift.batchSize=25",
                        "io.terrakube.policy.drift.maxJobsPerRun=50",
                        "io.terrakube.policy.drift.maxActiveJobs=3",
                        "io.terrakube.policy.drift.followUpDelayMinutes=5",
                        "io.terrakube.policy.drift.cooldownHours=24",
                        "io.terrakube.policy.evaluation.retentionCron=0 0 5 * * ?",
                        "io.terrakube.policy.evaluation.retentionDays=30",
                        "io.terrakube.logs.live-tail-records=2500",
                        "io.terrakube.logs.stream-cleanup.cron=0 */5 * * * ?",
                        "io.terrakube.logs.stream-cleanup.grace-period-minutes=15",
                        "io.terrakube.logs.stream-cleanup.lookback-hours=12")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    PolicyProperties policy = ctx.getBean(PolicyProperties.class);
                    assertThat(policy.getDrift().getCron()).isEqualTo("0 0 3 * * ?");
                    assertThat(policy.getDrift().getBatchSize()).isEqualTo(25);
                    assertThat(policy.getDrift().getMaxJobsPerRun()).isEqualTo(50);
                    assertThat(policy.getDrift().getMaxActiveJobs()).isEqualTo(3);
                    assertThat(policy.getDrift().getFollowUpDelayMinutes()).isEqualTo(5);
                    assertThat(policy.getDrift().getCooldownHours()).isEqualTo(24);
                    assertThat(policy.getEvaluation().getRetentionCron()).isEqualTo("0 0 5 * * ?");
                    assertThat(policy.getEvaluation().getRetentionDays()).isEqualTo(30);

                    LogsProperties logs = ctx.getBean(LogsProperties.class);
                    assertThat(logs.getLiveTailRecords()).isEqualTo(2500);
                    assertThat(logs.getStreamCleanup().getCron()).isEqualTo("0 */5 * * * ?");
                    assertThat(logs.getStreamCleanup().getGracePeriodMinutes()).isEqualTo(15);
                    assertThat(logs.getStreamCleanup().getLookbackHours()).isEqualTo(12);
                });
    }

    @Test
    void bindsTokenAndSshProperties() {
        runner.withPropertyValues(
                        "io.terrakube.token.audience-validation=true",
                        "io.terrakube.token.extra-audiences=a,b",
                        "io.terrakube.token.max-days=90",
                        "io.terrakube.token.allow-pat-issuance=true",
                        "io.terrakube.ssh.host-key-verification=false",
                        "io.terrakube.ssh.known-hosts-file=/etc/terrakube/known_hosts")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    TokenProperties token = ctx.getBean(TokenProperties.class);
                    assertThat(token.getPat()).isEqualTo("cGF0LXNlY3JldA==");
                    assertThat(token.getInternal()).isEqualTo("aW50ZXJuYWwtc2VjcmV0");
                    assertThat(token.getIssuerUri()).isEqualTo("https://dex.example.com");
                    assertThat(token.getClientId()).isEqualTo("terrakube");
                    assertThat(token.isAudienceValidation()).isTrue();
                    assertThat(token.getExtraAudiences()).isEqualTo("a,b");
                    assertThat(token.getMaxDays()).isEqualTo(90);
                    assertThat(token.isAllowPatIssuance()).isTrue();

                    SshHostKeyProperties ssh = ctx.getBean(SshHostKeyProperties.class);
                    assertThat(ssh.isHostKeyVerification()).isFalse();
                    assertThat(ssh.getKnownHostsFile()).isEqualTo("/etc/terrakube/known_hosts");
                });
    }

    @Test
    void bindsDefaultsWithMultipleActiveProfiles() {
        runner.withPropertyValues("spring.profiles.active=test,extra")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(DynamicCredentialsProperties.class).getVault().getDeadlineSeconds()).isEqualTo(20);
                    assertThat(ctx.getBean(DynamicCredentialsProperties.class).getVault().getTotalDeadlineSeconds()).isEqualTo(40);
                    assertThat(ctx.getBean(WebhookProperties.class).getWorkspaceFanout().getConcurrency()).isEqualTo(4);
                    assertThat(ctx.getBean(NotificationProperties.class).getSsrf().isBlockPrivateNetworks()).isTrue();
                    assertThat(ctx.getBean(PolicyProperties.class).getDrift().getBatchSize()).isEqualTo(50);
                    assertThat(ctx.getBean(LogsProperties.class).getLiveTailRecords()).isEqualTo(5000);
                    assertThat(ctx.getBean(SshHostKeyProperties.class).isHostKeyVerification()).isTrue();
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"pat", "internal", "issuer-uri", "client-id"})
    void startupFailsWhenARequiredTokenSettingIsMissing(String key) {
        new ApplicationContextRunner()
                .withUserConfiguration(TestConfig.class)
                .withPropertyValues(Arrays.stream(REQUIRED_TOKEN_SETTINGS)
                        .filter(setting -> !setting.startsWith("io.terrakube.token." + key + "="))
                        .toArray(String[]::new))
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"pat", "internal", "issuer-uri", "client-id"})
    void startupFailsWhenARequiredTokenSettingIsAnUnresolvedPlaceholder(String key) {
        runner.withPropertyValues("io.terrakube.token." + key + "=${TerrakubeTestSettingThatIsNotSet}")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Configuration
    @EnableConfigurationProperties({
            DynamicCredentialsProperties.class,
            WebhookProperties.class,
            NotificationProperties.class,
            PolicyProperties.class,
            LogsProperties.class,
            TokenProperties.class,
            SshHostKeyProperties.class
    })
    static class TestConfig {
    }
}
