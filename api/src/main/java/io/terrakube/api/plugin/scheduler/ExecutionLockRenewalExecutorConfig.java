package io.terrakube.api.plugin.scheduler;

import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Spring-managed schedulers for the API:
 * <ul>
 *   <li>{@code taskScheduler}: preserves Spring Boot's auto-configured {@code @Scheduled} pool
 *       ({@code spring.task.scheduling.*}) so adding a dedicated scheduler does not suppress it.</li>
 *   <li>{@code executionLockRenewalScheduler}: isolated single-thread scheduler dedicated to
 *       extending active {@link ExecutionLease} locks every 30s without contention from other tasks.</li>
 * </ul>
 */
@Configuration
public class ExecutionLockRenewalExecutorConfig {

    @Bean(name = "taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler(ThreadPoolTaskSchedulerBuilder builder) {
        return builder.build();
    }

    @Bean(name = "executionLockRenewalScheduler")
    public ThreadPoolTaskScheduler executionLockRenewalScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("execution-lock-renewal-");
        scheduler.setDaemon(true);
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.initialize();
        return scheduler;
    }
}
