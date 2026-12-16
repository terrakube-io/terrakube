package io.terrakube.common.ssh;

import java.io.File;

import org.eclipse.jgit.transport.SshSessionFactory;
import org.eclipse.jgit.transport.sshd.JGitKeyCache;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.eclipse.jgit.transport.sshd.SshdSessionFactoryBuilder;
import org.eclipse.jgit.util.FS;

/**
 * The SSH session factories every git clone uses. They check host keys with the given
 * {@link ServerKeyDatabase} and never read an OpenSSH config file: job code running as the same
 * user can write {@code ~/.ssh/config}, and directives there such as {@code HostName}, {@code Port}
 * or {@code ProxyJump} would send a clone of a trusted host to another server, whose key would then
 * be checked (and pinned on first use) under that server's name.
 */
public final class JGitSshDefaults {

    private JGitSshDefaults() {
    }

    /**
     * Makes the host key check the JVM-wide default for JGit, so clones that do not set their own
     * SSH session factory (template, policy and tools repositories) are verified too.
     */
    public static void install(ServerKeyDatabase serverKeyDatabase) {
        File home = FS.DETECTED.userHome();
        SshSessionFactory.setInstance(builder(serverKeyDatabase)
                .setSshDirectory(new File(home, ".ssh"))
                .build(new JGitKeyCache()));
    }

    /**
     * A session factory builder that checks host keys with {@code serverKeyDatabase} and reads no
     * SSH config file. Callers add the SSH directory holding their key.
     */
    public static SshdSessionFactoryBuilder builder(ServerKeyDatabase serverKeyDatabase) {
        return new SshdSessionFactoryBuilder()
                .setServerKeyDatabase((homeDirectory, sshDirectory) -> serverKeyDatabase)
                .setHomeDirectory(FS.DETECTED.userHome())
                .setConfigFile(sshDirectory -> null);
    }
}
