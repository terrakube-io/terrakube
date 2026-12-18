package io.terrakube.executor.configuration;

import io.terrakube.common.ssh.JGitSshDefaults;
import io.terrakube.common.ssh.KnownHostKeys;
import io.terrakube.common.ssh.RedisSshHostKeyPins;
import io.terrakube.common.ssh.SshHostKeyProperties;
import io.terrakube.common.ssh.VerifyingServerKeyDatabase;
import io.terrakube.executor.configuration.security.InternalSecretLoader;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * SSH host key verification for workspace clones. Unknown hosts are pinned on first use in the
 * Redis hash the API shares, so a host first reached by a run is also pinned for the API and the
 * registry.
 */
@Configuration
@EnableConfigurationProperties(SshHostKeyProperties.class)
public class SshHostKeyConfiguration {

    @Bean
    public VerifyingServerKeyDatabase sshServerKeyDatabase(
            RedisConnectionFactory redisConnectionFactory,
            InternalSecretLoader internalSecretLoader,
            SshHostKeyProperties sshHostKeyProperties) {
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(
                KnownHostKeys.load(sshHostKeyProperties.getKnownHostsFile()),
                new RedisSshHostKeyPins(redisConnectionFactory, internalSecretLoader.getInternalSecret()),
                sshHostKeyProperties.isHostKeyVerification());
        JGitSshDefaults.install(database);
        return database;
    }
}
