package io.terrakube.executor.configuration;

import io.terrakube.common.ssh.JGitSshDefaults;
import io.terrakube.common.ssh.KnownHostKeys;
import io.terrakube.common.ssh.RedisSshHostKeyPins;
import io.terrakube.common.ssh.SshHostKeyPins;
import io.terrakube.common.ssh.SshHostKeyProperties;
import io.terrakube.common.ssh.VerifyingServerKeyDatabase;
import io.terrakube.executor.configuration.security.InternalSecretLoader;
import io.terrakube.executor.service.executor.JobExecutionWatchdog;
import io.terrakube.executor.service.ssh.ApiSshHostKeyPins;
import io.terrakube.executor.service.ssh.SshHostKeyPinClient;
import io.terrakube.executor.service.workspace.security.ApiRequestScope;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.util.Optional;

/**
 * SSH host key verification for workspace clones. In legacy Redis mode, unknown hosts are pinned on
 * first use in the Redis hash shared with the API. When {@code io.terrakube.executor.redis.enabled=false} (or Redis
 * is absent), the executor uses read-only API-backed {@link ApiSshHostKeyPins} without needing Redis
 * credentials or {@code InternalSecret}.
 */
@Configuration
@EnableConfigurationProperties(SshHostKeyProperties.class)
public class SshHostKeyConfiguration {

    @Bean
    public VerifyingServerKeyDatabase sshServerKeyDatabase(
            ObjectProvider<RedisConnectionFactory> redisConnectionFactoryProvider,
            ObjectProvider<JobExecutionWatchdog> watchdogProvider,
            InternalSecretLoader internalSecretLoader,
            SshHostKeyProperties sshHostKeyProperties,
            SshHostKeyPinClient sshHostKeyPinClient,
            @Value("${io.terrakube.executor.redis.enabled:true}") boolean redisEnabled) {
        RedisConnectionFactory redisConnectionFactory = redisConnectionFactoryProvider.getIfAvailable();
        SshHostKeyPins pins = (!redisEnabled || redisConnectionFactory == null)
                ? new ApiSshHostKeyPins(sshHostKeyPinClient, () -> Optional.ofNullable(watchdogProvider.getIfAvailable())
                        .flatMap(JobExecutionWatchdog::currentJob)
                        .filter(job -> job.getJobId() != null && !job.getJobId().isBlank())
                        .map(job -> new ApiRequestScope.Scope(
                                job.getOrganizationId(), job.getJobId(), job.getStepId())))
                : new RedisSshHostKeyPins(redisConnectionFactory, internalSecretLoader.getInternalSecret());
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(
                KnownHostKeys.load(sshHostKeyProperties.getKnownHostsFile()),
                pins,
                sshHostKeyProperties.isHostKeyVerification());
        JGitSshDefaults.install(database);
        return database;
    }
}
