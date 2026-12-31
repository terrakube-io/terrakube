package io.terrakube.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class ExecutorApplication {

	public static void main(String[] args) throws Exception {
        String role = System.getenv("ExecutorPullRole");
        if ("register".equals(role) || "supervisor".equals(role)) {
            var pull = new io.terrakube.executor.service.mode.pull.PullSupervisor(System.getenv("AzBuilderApiUrl"));
            if ("register".equals(role)) pull.enroll();
            else pull.supervise();
            return;
        }
		SpringApplication.run(ExecutorApplication.class, args);
	}

	@Bean
	@ConditionalOnMissingBean
	public ObjectMapper objectMapper() {
		return new ObjectMapper();
	}

}

