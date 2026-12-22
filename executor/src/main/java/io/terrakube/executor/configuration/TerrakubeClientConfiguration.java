package io.terrakube.executor.configuration;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Feign;
import feign.Request;
import feign.Retryer;
import feign.http2client.Http2Client;
import feign.jackson.JacksonDecoder;
import feign.jackson.JacksonEncoder;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.spring.autoconfigure.RestClientProperties;
import io.terrakube.executor.service.executor.ExecutorHeartbeatClient;
import io.terrakube.executor.service.ssh.SshHostKeyPinClient;
import io.terrakube.executor.service.workspace.security.ApiRequestScope;
import io.terrakube.executor.service.workspace.security.ExecutorTokenManager;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

@Slf4j
@Configuration
@EnableConfigurationProperties(RestClientProperties.class)
public class TerrakubeClientConfiguration {

    public TerrakubeClient terrakubeClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity) {
        return terrakubeClient(restClientProperties, workspaceSecurity, new ObjectMapper(), null, false);
    }

    public TerrakubeClient terrakubeClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity,
            ObjectMapper sharedObjectMapper) {
        return terrakubeClient(restClientProperties, workspaceSecurity, sharedObjectMapper, null, false);
    }

    @Bean
    public TerrakubeClient terrakubeClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity,
            ObjectMapper sharedObjectMapper,
            @Autowired(required = false) ExecutorTokenManager executorTokenManager,
            @Value("${io.terrakube.executor.bootstrap-auth.enabled:false}") boolean bootstrapAuthEnabled) {
        return feignBuilder(restClientProperties, workspaceSecurity, sharedObjectMapper, executorTokenManager, bootstrapAuthEnabled)
                .target(TerrakubeClient.class, restClientProperties.getUrl());
    }

    public SshHostKeyPinClient sshHostKeyPinClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity) {
        return sshHostKeyPinClient(restClientProperties, workspaceSecurity, new ObjectMapper(), null, false);
    }

    public SshHostKeyPinClient sshHostKeyPinClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity,
            ObjectMapper sharedObjectMapper) {
        return sshHostKeyPinClient(restClientProperties, workspaceSecurity, sharedObjectMapper, null, false);
    }

    @Bean
    public SshHostKeyPinClient sshHostKeyPinClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity,
            ObjectMapper sharedObjectMapper,
            @Autowired(required = false) ExecutorTokenManager executorTokenManager,
            @Value("${io.terrakube.executor.bootstrap-auth.enabled:false}") boolean bootstrapAuthEnabled) {
        return feignBuilder(restClientProperties, workspaceSecurity, sharedObjectMapper, executorTokenManager, bootstrapAuthEnabled)
                .options(new Request.Options(5, TimeUnit.SECONDS, 5, TimeUnit.SECONDS, true))
                .retryer(Retryer.NEVER_RETRY)
                .target(SshHostKeyPinClient.class, restClientProperties.getUrl());
    }

    public ExecutorHeartbeatClient executorHeartbeatClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity) {
        return executorHeartbeatClient(restClientProperties, workspaceSecurity, new ObjectMapper(), null, false);
    }

    public ExecutorHeartbeatClient executorHeartbeatClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity,
            ObjectMapper sharedObjectMapper) {
        return executorHeartbeatClient(restClientProperties, workspaceSecurity, sharedObjectMapper, null, false);
    }

    @Bean
    public ExecutorHeartbeatClient executorHeartbeatClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity,
            ObjectMapper sharedObjectMapper,
            @Autowired(required = false) ExecutorTokenManager executorTokenManager,
            @Value("${io.terrakube.executor.bootstrap-auth.enabled:false}") boolean bootstrapAuthEnabled) {
        return feignBuilder(restClientProperties, workspaceSecurity, sharedObjectMapper, executorTokenManager, bootstrapAuthEnabled)
                .options(new Request.Options(2, TimeUnit.SECONDS, 5, TimeUnit.SECONDS, true))
                .retryer(Retryer.NEVER_RETRY)
                .target(ExecutorHeartbeatClient.class, restClientProperties.getUrl());
    }

    private Feign.Builder feignBuilder(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity,
            ObjectMapper sharedObjectMapper,
            ExecutorTokenManager executorTokenManager,
            boolean bootstrapAuthEnabled) {
        ObjectMapper objectMapper = sharedObjectMapper.copy();
        objectMapper.setSerializationInclusion(JsonInclude.Include.NON_NULL);
        objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

        Feign.Builder builder = Feign.builder()
                .encoder(new JacksonEncoder(objectMapper))
                .decoder(new JacksonDecoder(objectMapper))
                .client(new Http2Client());

        if (!restClientProperties.isEnableSecurity()) {
            return builder;
        }

        return builder.requestInterceptor(template -> {
            String path = template.path();
            ApiRequestScope.Scope scope = ApiRequestScope.resolve(path);
            String token;
            if (bootstrapAuthEnabled) {
                if (executorTokenManager == null) throw new IllegalStateException("Bootstrap token manager required");
                if (scope != null) {
                    token = executorTokenManager.getExecutorServiceToken(
                            scope.organizationId(), scope.jobId(), scope.stepId());
                } else if (isJoblessInternalPath(path)) {
                    token = executorTokenManager.getActiveExecutorServiceToken();
                } else {
                    throw new IllegalStateException("Refusing to call the Terrakube API without a job: "
                            + template.method() + " " + path);
                }
            } else {
                // One token per request, for the job the request is about and nothing else.
                if (scope == null) {
                    throw new IllegalStateException("Refusing to call the Terrakube API without a job: "
                            + template.method() + " " + path);
                }
                token = workspaceSecurity.generateServiceToken(
                        1, scope.organizationId(), scope.jobId(), scope.stepId());
            }
            template.header("Authorization", "Bearer " + token);
        });
    }

    private static boolean isJoblessInternalPath(String path) {
        return path != null && (path.startsWith("/api/v1/internal/tokens/refresh")
                || path.startsWith("/api/v1/internal/binaries/")
                || path.startsWith("/internal/v1/ssh-host-key-pins"));
    }
}
