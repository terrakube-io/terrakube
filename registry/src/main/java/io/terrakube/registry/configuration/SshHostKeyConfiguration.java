package io.terrakube.registry.configuration;

import io.terrakube.common.ssh.JGitSshDefaults;
import io.terrakube.common.ssh.KnownHostKeys;
import io.terrakube.common.ssh.VerifyingServerKeyDatabase;
import io.terrakube.registry.service.ssh.ApiSshHostKeyPins;
import io.terrakube.registry.service.ssh.SshHostKeyPinClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** SSH host key verification for module clones; pins are read from the API, never written. */
@Configuration
public class SshHostKeyConfiguration {

    @Bean
    public VerifyingServerKeyDatabase sshServerKeyDatabase(
            SshHostKeyPinClient sshHostKeyPinClient,
            @Value("${io.terrakube.ssh.host-key-verification:true}") boolean enabled,
            @Value("${io.terrakube.ssh.known-hosts-file:}") String knownHostsFile) {
        VerifyingServerKeyDatabase database = new VerifyingServerKeyDatabase(KnownHostKeys.load(knownHostsFile),
                new ApiSshHostKeyPins(sshHostKeyPinClient), enabled);
        JGitSshDefaults.install(database);
        return database;
    }
}
