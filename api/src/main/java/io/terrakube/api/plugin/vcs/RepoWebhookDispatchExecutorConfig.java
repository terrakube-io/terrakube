package io.terrakube.api.plugin.vcs;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
public class RepoWebhookDispatchExecutorConfig {

    // Bounded, dedicated pool for the immediate-dispatch path (RepoWebhookService.acceptV2Webhook
    // calling RepoWebhookDispatchService.dispatchAsync right after the HTTP response to GitHub
    // would otherwise be blocked on). Without a named executor here, Spring's @Async falls back to
    // the unbounded SimpleAsyncTaskExecutor (a new thread per call, no queue, no cap) - a burst of
    // webhook deliveries (e.g. a force-push touching many shared-webhook repos at once) could spawn
    // unbounded concurrent fan-outs all competing for the same DB connection pool and the same
    // GitHub API rate limit. A full queue rejects rather than blocks the caller: the row stays
    // PENDING and RepoWebhookDeliveryPollerJob picks it up on its next tick, so a rejection is safe,
    // not lossy.
    @Bean("repoWebhookDispatchExecutor")
    public ThreadPoolTaskExecutor repoWebhookDispatchExecutor(WebhookProperties webhookProperties) {
        WebhookProperties.Dispatch.Executor props = webhookProperties.getDispatch().getExecutor();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(props.getCorePoolSize());
        executor.setMaxPoolSize(props.getMaxPoolSize());
        executor.setQueueCapacity(props.getQueueCapacity());
        executor.setThreadNamePrefix("webhook-dispatch-");
        executor.initialize();
        return executor;
    }
}
