package io.terrakube.api.plugin.binary;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
public class BinaryCacheExecutorConfig {

    @Bean("binaryCacheDownloadExecutor")
    public ThreadPoolTaskExecutor binaryCacheDownloadExecutor(
            @Value("${io.terrakube.binary-cache.max-concurrent-downloads:3}") int maxConcurrentDownloads,
            @Value("${io.terrakube.binary-cache.max-queued-downloads:32}") int maxQueuedDownloads) {
        int workers = Math.max(1, maxConcurrentDownloads);
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(workers);
        executor.setMaxPoolSize(workers);
        // Bounded: a download that does not fit is rejected, and the executor asking for it polls again.
        executor.setQueueCapacity(Math.max(1, maxQueuedDownloads));
        executor.setThreadNamePrefix("binary-cache-download-");
        executor.setDaemon(true);
        // A running download is interrupted on shutdown. Without acceptTasksAfterContextClose, Spring first waits
        // for it until spring.lifecycle.timeout-per-shutdown-phase (30s by default) runs out.
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAcceptTasksAfterContextClose(true);
        return executor;
    }
}
