package io.terrakube.registry.configuration;

import io.terrakube.common.ssh.JGitSshDefaults;
import io.terrakube.common.ssh.KnownHostKeys;
import io.terrakube.common.ssh.SshHostKeyProperties;
import io.terrakube.common.ssh.VerifyingServerKeyDatabase;
import io.terrakube.registry.service.ssh.ApiSshHostKeyPins;
import io.terrakube.registry.service.ssh.SshHostKeyPinClient;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** SSH host key verification for module clones; pins are read from the API, never written. */
@Configuration
@EnableConfigurationProperties(SshHostKeyProperties.class)
public class SshHostKeyConfiguration {

    @Bean
    public VerifyingServerKeyDatabase sshServerKeyDatabase(
            SshHostKeyPinClient sshHostKeyPinClient,
            SshHostKeyProperties sshHostKeyProperties) {
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(
                KnownHostKeys.load(sshHostKeyProperties.getKnownHostsFile()),
                new ApiSshHostKeyPins(sshHostKeyPinClient),
                sshHostKeyProperties.isHostKeyVerification());
        JGitSshDefaults.install(database);
        return database;
    }
}
