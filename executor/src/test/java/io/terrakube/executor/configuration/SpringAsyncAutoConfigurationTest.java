package io.terrakube.executor.configuration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.io.IOException;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class SpringAsyncAutoConfigurationTest {

    @Test
    void threadPoolTaskExecutorIsSingleThreadedWithNoLocalQueue() throws IOException {
        Properties appProperties = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TaskExecutionAutoConfiguration.class))
                .withUserConfiguration(SpringAsyncAutoConfiguration.class)
                .withPropertyValues(
                        "spring.task.execution.pool.core-size=" + appProperties.getProperty("spring.task.execution.pool.core-size"),
                        "spring.task.execution.pool.max-size=" + appProperties.getProperty("spring.task.execution.pool.max-size"),
                        "spring.task.execution.pool.queue-capacity=" + appProperties.getProperty("spring.task.execution.pool.queue-capacity"),
                        "spring.task.execution.thread-name-prefix=" + appProperties.getProperty("spring.task.execution.thread-name-prefix"))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ThreadPoolTaskExecutor executor = context.getBean("threadPoolTaskExecutor", ThreadPoolTaskExecutor.class);

                    // createJob() relies on this pool never running two jobs on the same pod at once, and on
                    // never silently queuing a second one behind the first - see the comment on
                    // SpringAsyncAutoConfiguration.threadPoolTaskExecutor(). If either of these ever changes,
                    // that guarantee silently breaks.
                    assertThat(executor.getCorePoolSize()).isEqualTo(1);
                    assertThat(executor.getMaxPoolSize()).isEqualTo(1);
                    assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity()).isEqualTo(0);
                    assertThat(executor.getThreadNamePrefix()).isEqualTo("terrakube-executor-job-");
                });
    }

}
