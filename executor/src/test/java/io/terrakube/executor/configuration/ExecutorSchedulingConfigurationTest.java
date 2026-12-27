package io.terrakube.executor.configuration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.SchedulingConfiguration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ExecutorSchedulingConfigurationTest {

    static class AsyncProbe {
        @Async
        void runAsync(CountDownLatch ran, AtomicReference<String> threadName) {
            threadName.compareAndSet(null, Thread.currentThread().getName());
            ran.countDown();
        }
    }

    @Test
    void keepsWatchdogIsolatedWithoutBreakingAsyncExecutor() throws Exception {
        CountDownLatch defaultRan = new CountDownLatch(1);
        CountDownLatch watchdogRan = new CountDownLatch(1);
        CountDownLatch asyncRan = new CountDownLatch(1);
        AtomicReference<String> defaultThread = new AtomicReference<>();
        AtomicReference<String> watchdogThread = new AtomicReference<>();
        AtomicReference<String> asyncThread = new AtomicReference<>();

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        TaskExecutionAutoConfiguration.class,
                        TaskSchedulingAutoConfiguration.class))
                .withUserConfiguration(
                        SpringAsyncAutoConfiguration.class,
                        SchedulingConfiguration.class,
                        ExecutorThreadPoolConfiguration.class)
                .withBean("defaultProbe", Object.class, () -> new Object() {
                    @Scheduled(fixedDelay = 10)
                    void runDefault() {
                        defaultThread.compareAndSet(null, Thread.currentThread().getName());
                        defaultRan.countDown();
                    }
                })
                .withBean("watchdogProbe", Object.class, () -> new Object() {
                    @Scheduled(fixedDelay = 10, scheduler = "watchdogTaskScheduler")
                    void runWatchdog() {
                        watchdogThread.compareAndSet(null, Thread.currentThread().getName());
                        watchdogRan.countDown();
                    }
                })
                .withBean(AsyncProbe.class)
                .run(context -> {
                    ThreadPoolTaskScheduler defaultScheduler =
                            context.getBean("taskScheduler", ThreadPoolTaskScheduler.class);
                    ThreadPoolTaskScheduler watchdogScheduler =
                            context.getBean("watchdogTaskScheduler", ThreadPoolTaskScheduler.class);
                    ThreadPoolTaskExecutor jobExecutor =
                            context.getBean("threadPoolTaskExecutor", ThreadPoolTaskExecutor.class);

                    assertThat(defaultScheduler).isNotSameAs(watchdogScheduler);
                    assertThat(jobExecutor.getThreadNamePrefix()).isEqualTo("terrakube-executor-job-");
                    assertThat(defaultRan.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(watchdogRan.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(defaultThread.get())
                            .startsWith("scheduling-")
                            .doesNotStartWith("job-watchdog-");
                    assertThat(watchdogThread.get()).startsWith("job-watchdog-");

                    context.getBean(AsyncProbe.class).runAsync(asyncRan, asyncThread);
                    assertThat(asyncRan.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(asyncThread.get()).startsWith("terrakube-executor-job-");
                });
    }
}
