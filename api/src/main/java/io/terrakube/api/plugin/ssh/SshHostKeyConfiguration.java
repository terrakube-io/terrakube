package io.terrakube.api.plugin.ssh;

import io.terrakube.common.ssh.JGitSshDefaults;
import io.terrakube.common.ssh.KnownHostKeys;
import io.terrakube.common.ssh.RedisSshHostKeyPins;
import io.terrakube.common.ssh.SshHostKeyPins;
import io.terrakube.common.ssh.SshHostKeyProperties;
import io.terrakube.common.ssh.VerifyingServerKeyDatabase;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * SSH host key verification for the API's git clones (module refresh). The API pins unknown
 * hosts on first use in Redis, which the executor shares and the registry reads through
 * {@link InternalSshHostKeyPinController}.
 */
@Configuration
@EnableConfigurationProperties(SshHostKeyProperties.class)
public class SshHostKeyConfiguration {

    @Bean
    public SshHostKeyPins sshHostKeyPins(RedisConnectionFactory redisConnectionFactory,
            @Value("${io.terrakube.token.internal:}") String internalSecret) {
        return new RedisSshHostKeyPins(redisConnectionFactory, internalSecret);
    }

    @Bean
    public VerifyingServerKeyDatabase sshServerKeyDatabase(
            SshHostKeyPins sshHostKeyPins,
            SshHostKeyProperties sshHostKeyProperties) {
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(
                KnownHostKeys.load(sshHostKeyProperties.getKnownHostsFile()),
                sshHostKeyPins,
                sshHostKeyProperties.isHostKeyVerification());
        JGitSshDefaults.install(database);
        return database;
    }
}
