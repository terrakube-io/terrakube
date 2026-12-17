package io.terrakube.executor.configuration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
public class OpaExecutorConfiguration {

    @Bean(name = "opaEvaluationExecutor")
    public ThreadPoolTaskExecutor opaEvaluationExecutor(OpaProperties opaProperties) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(opaProperties.getConcurrency().getCore());
        executor.setMaxPoolSize(opaProperties.getConcurrency().getMax());
        executor.setThreadNamePrefix("opa-eval-");
        executor.initialize();
        return executor;
    }
}
