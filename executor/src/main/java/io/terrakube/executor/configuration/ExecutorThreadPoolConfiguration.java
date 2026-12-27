package io.terrakube.executor.configuration;

import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Spring-managed executors and schedulers for the executor module.
 *
 * <p>Declares {@code taskScheduler} from Spring Boot's auto-configured builder so adding dedicated
 * {@link ThreadPoolTaskScheduler} beans does not suppress {@code @Scheduled} scheduling for
 * {@code LogsServiceApi}. Keeps {@code watchdogTaskScheduler} isolated from the default
 * {@code taskScheduler} so slow log-batch flushes cannot starve heartbeats. None of the executor or
 * scheduler beans here is marked {@code @Primary}, preserving {@link SpringAsyncAutoConfiguration}'s
 * single-thread {@code @Async} executor ({@code terrakube-executor-job-*}) for job execution.
 */
@Configuration
public class ExecutorThreadPoolConfiguration {

    @Bean(name = "taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler(ThreadPoolTaskSchedulerBuilder builder) {
        return builder.build();
    }

    @Bean(name = "watchdogTaskScheduler")
    public ThreadPoolTaskScheduler watchdogTaskScheduler() {
        return createWatchdogTaskScheduler();
    }

    @Bean(name = "structuredOutputPersistenceExecutor")
    public ThreadPoolTaskExecutor structuredOutputPersistenceExecutor() {
        return createStructuredOutputPersistenceExecutor();
    }

    @Bean(name = "structuredOutputRecoveryScheduler")
    public ThreadPoolTaskScheduler structuredOutputRecoveryScheduler() {
        return createStructuredOutputRecoveryScheduler();
    }

    @Bean(name = "stepOutputPartsScheduler")
    public ThreadPoolTaskScheduler stepOutputPartsScheduler() {
        return createStepOutputPartsScheduler();
    }

    /**
     * Bounded pool shared by {@code BashEngine}, {@code GroovyEngine}, and
     * {@code InfracostExecutorServiceImpl} via {@code ProcessLauncher}. Each launched process
     * concurrently occupies 3 tasks (stdout reader, stderr reader, and exit/drain waiter), so
     * {@code corePoolSize} must stay at least 3 per concurrent process to prevent self-deadlock.
     * A {@code ThreadPoolExecutor} only grows past its core size once the queue is full, so the core
     * size equals the maximum (4 concurrent processes) and idle threads time out instead.
     */
    @Bean(name = "processLauncherExecutor")
    public ThreadPoolTaskExecutor processLauncherExecutor() {
        return createProcessLauncherExecutor();
    }

    public static ThreadPoolTaskScheduler createWatchdogTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("job-watchdog-");
        scheduler.setDaemon(true);
        scheduler.initialize();
        return scheduler;
    }

    public static ThreadPoolTaskExecutor createStructuredOutputPersistenceExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(1);
        executor.setThreadNamePrefix("structured-output-persistence-");
        executor.setDaemon(true);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(5);
        executor.initialize();
        return executor;
    }

    public static ThreadPoolTaskScheduler createStructuredOutputRecoveryScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("structured-output-recovery-");
        scheduler.setDaemon(true);
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.initialize();
        return scheduler;
    }

    public static ThreadPoolTaskScheduler createStepOutputPartsScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("step-output-parts-");
        scheduler.setDaemon(true);
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        scheduler.initialize();
        return scheduler;
    }

    public static ThreadPoolTaskExecutor createProcessLauncherExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(12);
        executor.setMaxPoolSize(12);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("process-launcher-");
        executor.setDaemon(true);
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }
}
