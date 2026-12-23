package io.terrakube.api.plugin.binary;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BinaryCacheExecutorConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(BinaryCacheExecutorConfig.class);

    @Test
    void boundsDownloadsAndInterruptsThemWhenTheContextCloses() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        AtomicLong closing = new AtomicLong();

        runner.withPropertyValues(
                "io.terrakube.binary-cache.max-concurrent-downloads=1",
                "io.terrakube.binary-cache.max-queued-downloads=1").run(context -> {
            ThreadPoolTaskExecutor executor = context.getBean("binaryCacheDownloadExecutor", ThreadPoolTaskExecutor.class);
            executor.execute(() -> {
                worker.set(Thread.currentThread());
                started.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    interrupted.countDown();
                }
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(worker.get().getName()).startsWith("binary-cache-download-");
            assertThat(worker.get().isDaemon()).isTrue();

            executor.execute(() -> { });
            assertThatThrownBy(() -> executor.execute(() -> { })).isInstanceOf(RejectedExecutionException.class);
            closing.set(System.nanoTime());
        });
        Duration close = Duration.ofNanos(System.nanoTime() - closing.get());

        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        // Well below the 10 seconds a context waits for a lifecycle phase by default.
        assertThat(close).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void keepsAtLeastOneWorkerAndOneQueueSlot() {
        runner.withPropertyValues(
                "io.terrakube.binary-cache.max-concurrent-downloads=0",
                "io.terrakube.binary-cache.max-queued-downloads=0").run(context -> {
            ThreadPoolTaskExecutor executor = context.getBean("binaryCacheDownloadExecutor", ThreadPoolTaskExecutor.class);
            assertThat(executor.getCorePoolSize()).isEqualTo(1);
            assertThat(executor.getMaxPoolSize()).isEqualTo(1);
            assertThat(executor.getQueueCapacity()).isEqualTo(1);
        });
    }
}
