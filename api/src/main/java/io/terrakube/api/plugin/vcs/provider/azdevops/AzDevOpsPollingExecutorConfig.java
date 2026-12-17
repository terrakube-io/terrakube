package io.terrakube.api.plugin.vcs.provider.azdevops;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
@ConditionalOnProperty(name = "io.terrakube.vcs.azuredevops.polling.enabled", havingValue = "true")
public class AzDevOpsPollingExecutorConfig {

    private static final int MAX_POLL_THREADS = 8;

    @Bean("azDevOpsPollingExecutor")
    public ThreadPoolTaskExecutor azDevOpsPollingExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(MAX_POLL_THREADS);
        executor.setMaxPoolSize(MAX_POLL_THREADS);
        // The queue is left unbounded on purpose, as with the former newFixedThreadPool(8): poll() submits one
        // task per Azure DevOps webhook and waits for all of them before the next fixed-delay run, so it never
        // holds more than one cycle's webhooks. A bounded queue would reject polls once there are more webhooks.
        executor.setThreadNamePrefix("azdo-poll-");
        executor.setDaemon(true);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }
}
