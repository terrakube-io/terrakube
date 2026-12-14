package io.terrakube.api.plugin.ssh;

import io.terrakube.common.ssh.JGitSshDefaults;
import io.terrakube.common.ssh.KnownHostKeys;
import io.terrakube.common.ssh.RedisSshHostKeyPins;
import io.terrakube.common.ssh.SshHostKeyPins;
import io.terrakube.common.ssh.VerifyingServerKeyDatabase;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * SSH host key verification for the API's git clones (module refresh). The API pins unknown
 * hosts on first use in Redis, which the executor shares and the registry reads through
 * {@link InternalSshHostKeyPinController}.
 */
@Configuration
public class SshHostKeyConfiguration {

    @Bean
    public SshHostKeyPins sshHostKeyPins(RedisConnectionFactory redisConnectionFactory,
            @Value("${io.terrakube.token.internal:}") String internalSecret) {
        return new RedisSshHostKeyPins(redisConnectionFactory, internalSecret);
    }

    @Bean
    public VerifyingServerKeyDatabase sshServerKeyDatabase(
            SshHostKeyPins sshHostKeyPins,
            @Value("${io.terrakube.ssh.host-key-verification:true}") boolean enabled,
            @Value("${io.terrakube.ssh.known-hosts-file:}") String knownHostsFile) {
        VerifyingServerKeyDatabase database =
                new VerifyingServerKeyDatabase(KnownHostKeys.load(knownHostsFile), sshHostKeyPins, enabled);
        JGitSshDefaults.install(database);
        return database;
    }
}
