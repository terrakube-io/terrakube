package io.terrakube.executor.service.mode.batch;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.executor.configuration.ExecutorFlagsProperties;
import io.terrakube.executor.configuration.security.EncryptionService;
import io.terrakube.executor.service.executor.ExecutorJob;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.mode.bootstrap.ExecutorClaimClient;
import io.terrakube.executor.service.shutdown.ShutdownServiceImpl;
import io.terrakube.executor.service.workspace.security.ExecutorTokenManager;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

@Slf4j
@Service
@NoArgsConstructor
public class BatchModeServiceImpl implements ApplicationListener<ContextRefreshedEvent> {

    @Autowired
    ExecutorJob executorJob;

    @Autowired
    ExecutorFlagsProperties executorFlagsProperties;

    @Autowired
    EncryptionService encryptionService;

    @Autowired
    ShutdownServiceImpl shutdownService;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired(required = false)
    ExecutorClaimClient executorClaimClient;

    @Autowired(required = false)
    ExecutorTokenManager executorTokenManager;

    @Value("${io.terrakube.executor.bootstrap-auth.enabled:false}")
    boolean bootstrapAuthEnabled;

    public BatchModeServiceImpl(
            ExecutorJob executorJob,
            ExecutorFlagsProperties executorFlagsProperties,
            EncryptionService encryptionService,
            ShutdownServiceImpl shutdownService) {
        this(executorJob, executorFlagsProperties, encryptionService, shutdownService, new ObjectMapper());
    }

    public BatchModeServiceImpl(
            ExecutorJob executorJob,
            ExecutorFlagsProperties executorFlagsProperties,
            EncryptionService encryptionService,
            ShutdownServiceImpl shutdownService,
            ObjectMapper objectMapper) {
        this.executorJob = executorJob;
        this.executorFlagsProperties = executorFlagsProperties;
        this.encryptionService = encryptionService;
        this.shutdownService = shutdownService;
        this.objectMapper = objectMapper;
    }

    @Override
    public void onApplicationEvent(ContextRefreshedEvent contextRefreshedEvent) {
        log.info("Ephemeral mode is enable: {}", executorFlagsProperties.isEphemeral());
        if (executorFlagsProperties.isEphemeral()) {
            try {
                log.info("Running in ephemeral mode....");
                TerraformJob terraformJob;
                String bootstrapToken = executorFlagsProperties.getBootstrapToken();
                boolean useBootstrap = bootstrapAuthEnabled
                        || (bootstrapToken != null && !bootstrapToken.isBlank());
                if (useBootstrap) {
                    if (executorClaimClient == null) {
                        throw new IllegalStateException("ExecutorClaimClient is required for bootstrap claim");
                    }
                    if (bootstrapToken == null || bootstrapToken.isBlank()) {
                        throw new IllegalStateException("ExecutorBootstrapToken is required when bootstrap-auth is enabled");
                    }
                    terraformJob = executorClaimClient.claim(bootstrapToken.trim());
                    if (executorTokenManager != null) {
                        executorTokenManager.register(terraformJob);
                    }
                } else {
                    String encryptedBatchJob = new String(Base64.getDecoder().decode(executorFlagsProperties.getEphemeralJobData()), StandardCharsets.UTF_8);
                    String batchJob = encryptionService.decrypt(encryptedBatchJob);
                    ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();
                    terraformJob = mapper.readValue(batchJob, TerraformJob.class);
                }
                log.info("Creating ephemeral job....");
                executorJob.createJob(terraformJob);
            } catch (Exception exception) {
                log.error("Failed to process ephemeral batch job: {}. Ephemeral payload failed claim or decryption; API and executor versions must match.",
                        exception.getMessage());
                // Deliberately exit with code 1 (Job Failed) rather than closing the context from
                // inside ContextRefreshedEvent, which causes subsequent listeners to fail with IllegalStateException.
                shutdownService.shutdownApplication(1);
            }
        }
    }
}
