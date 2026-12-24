package io.terrakube.common.ssh;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for SSH host key verification during JGit clones.
 */
@ConfigurationProperties(prefix = "io.terrakube.ssh")
public class SshHostKeyProperties {

    /**
     * Whether SSH host keys are verified against built-in keys, the configured known_hosts file,
     * and Redis-backed TOFU pins.
     */
    private boolean hostKeyVerification = true;

    /**
     * Optional OpenSSH known_hosts file path for self-hosted Git servers or rotated host keys.
     */
    private String knownHostsFile = "";

    public boolean isHostKeyVerification() {
        return hostKeyVerification;
    }

    public void setHostKeyVerification(boolean hostKeyVerification) {
        this.hostKeyVerification = hostKeyVerification;
    }

    public String getKnownHostsFile() {
        return knownHostsFile;
    }

    public void setKnownHostsFile(String knownHostsFile) {
        this.knownHostsFile = knownHostsFile;
    }
}
