package io.terrakube.executor.configuration;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Feign;
import feign.Request;
import feign.RequestInterceptor;
import feign.http2client.Http2Client;
import feign.jackson.JacksonDecoder;
import feign.jackson.JacksonEncoder;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.spring.autoconfigure.RestClientProperties;
import io.terrakube.executor.service.executor.ExecutorHeartbeatClient;
import io.terrakube.executor.service.workspace.security.ApiRequestScope;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

@Slf4j
@Configuration
@EnableConfigurationProperties(RestClientProperties.class)
public class TerrakubeClientConfiguration {

    @Bean
    public TerrakubeClient terrakubeClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity) {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.setSerializationInclusion(JsonInclude.Include.NON_NULL);
        objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

        if (!restClientProperties.isEnableSecurity()) {
            return Feign.builder()
                    .encoder(new JacksonEncoder(objectMapper))
                    .decoder(new JacksonDecoder(objectMapper))
                    .client(new Http2Client())
                    .target(TerrakubeClient.class, restClientProperties.getUrl());
        }

        return Feign.builder()
                .encoder(new JacksonEncoder(objectMapper))
                .decoder(new JacksonDecoder(objectMapper))
                .client(new Http2Client())
                .requestInterceptor(serviceTokenInterceptor(workspaceSecurity))
                .target(TerrakubeClient.class, restClientProperties.getUrl());
    }

    /**
     * The job heartbeat through the API, with the same per-job token as {@link #terrakubeClient}. Short
     * timeouts: it runs on the scheduler thread every 15 seconds, and a late one is replaced by the next.
     */
    @Bean
    public ExecutorHeartbeatClient executorHeartbeatClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity) {
        Feign.Builder builder = Feign.builder()
                .client(new Http2Client())
                .options(new Request.Options(5, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, false));
        if (restClientProperties.isEnableSecurity()) {
            builder.requestInterceptor(serviceTokenInterceptor(workspaceSecurity));
        }
        return builder.target(ExecutorHeartbeatClient.class, restClientProperties.getUrl());
    }

    private static RequestInterceptor serviceTokenInterceptor(WorkspaceSecurity workspaceSecurity) {
        return template -> {
            // One token per request, for the job the request is about and nothing else.
            ApiRequestScope.Scope scope = ApiRequestScope.resolve(template.path());
            if (scope == null) {
                throw new IllegalStateException("Refusing to call the Terrakube API without a job: "
                        + template.method() + " " + template.path());
            }
            String token = workspaceSecurity.generateServiceToken(
                    1, scope.organizationId(), scope.jobId(), scope.stepId());
            template.header("Authorization", "Bearer " + token);
        };
    }
}
