package io.terrakube.executor.configuration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import static org.assertj.core.api.Assertions.assertThat;

class SpringAsyncAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(TaskExecutionAutoConfiguration.class))
            .withUserConfiguration(SpringAsyncAutoConfiguration.class);

    @Test
    void threadPoolTaskExecutorIsSingleThreadedWithNoLocalQueue() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertSingleThreadedWithNoLocalQueue(context.getBean("threadPoolTaskExecutor", ThreadPoolTaskExecutor.class));
        });
    }

    @Test
    void poolPropertiesCannotRaiseTheBounds() {
        runner.withPropertyValues(
                        "spring.task.execution.pool.core-size=4",
                        "spring.task.execution.pool.max-size=8",
                        "spring.task.execution.pool.queue-capacity=10",
                        "spring.task.execution.thread-name-prefix=other-")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertSingleThreadedWithNoLocalQueue(context.getBean("threadPoolTaskExecutor", ThreadPoolTaskExecutor.class));
                });
    }

    // createJob() relies on this pool never running two jobs on the same pod at once, and on never silently
    // queuing a second one behind the first - see the comment on
    // SpringAsyncAutoConfiguration.threadPoolTaskExecutor(). If either of these ever changes, that guarantee
    // silently breaks.
    private static void assertSingleThreadedWithNoLocalQueue(ThreadPoolTaskExecutor executor) {
        assertThat(executor.getCorePoolSize()).isEqualTo(1);
        assertThat(executor.getMaxPoolSize()).isEqualTo(1);
        assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity()).isZero();
        assertThat(executor.getThreadNamePrefix()).isEqualTo("terrakube-executor-job-");
    }
}
