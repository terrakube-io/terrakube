package io.terrakube.executor.configuration;

import io.terrakube.common.ssh.JGitSshDefaults;
import io.terrakube.common.ssh.KnownHostKeys;
import io.terrakube.executor.configuration.security.InternalSecretLoader;
import io.terrakube.common.ssh.RedisSshHostKeyPins;
import io.terrakube.common.ssh.VerifyingServerKeyDatabase;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * SSH host key verification for workspace clones. Unknown hosts are pinned on first use in the
 * Redis hash the API shares, so a host first reached by a run is also pinned for the API and the
 * registry.
 */
@Configuration
public class SshHostKeyConfiguration {

    @Bean
    public VerifyingServerKeyDatabase sshServerKeyDatabase(
            RedisConnectionFactory redisConnectionFactory,
            InternalSecretLoader internalSecretLoader,
            @Value("${io.terrakube.ssh.host-key-verification:true}") boolean enabled,
            @Value("${io.terrakube.ssh.known-hosts-file:}") String knownHostsFile) {
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(KnownHostKeys.load(knownHostsFile),
                new RedisSshHostKeyPins(redisConnectionFactory, internalSecretLoader.getInternalSecret()), enabled);
        JGitSshDefaults.install(database);
        return database;
    }
}
