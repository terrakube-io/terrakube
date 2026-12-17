package io.terrakube.api.plugin.context;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

@Configuration
public class ContextReadExecutorConfig {

    @Bean("contextReadExecutor")
    public ThreadPoolTaskExecutor contextReadExecutor(ContextProperties properties) {
        return createContextReadExecutor(properties);
    }

    static ThreadPoolTaskExecutor createContextReadExecutor(ContextProperties properties) {
        int workers = Math.max(1, properties.getReadWorkers());
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(Math.min(2, workers));
        executor.setMaxPoolSize(workers);
        executor.setKeepAliveSeconds(60);
        executor.setQueueCapacity(Math.max(1, properties.getReadQueueCapacity()));
        executor.setThreadNamePrefix("context-read-");
        executor.setDaemon(true);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }
}
