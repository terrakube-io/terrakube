package io.terrakube.api.plugin.ssh;


import lombok.Builder;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.transport.sshd.JGitKeyCache;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.eclipse.jgit.transport.sshd.SshdSessionFactory;
import io.terrakube.common.ssh.JGitSshDefaults;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Objects;

@Builder
@Slf4j
public class TerrakubeSshdSessionFactory {

    private static String SSH_FOLDER = "%s/.terraform-spring-boot/ssh/%s/%s";

    private String sshId;
    private String sshFileName;
    private String privateKey;
    // Verifies the git server's host key (GHSA-rm8m-crfj-q73q); required, there is no accept-all default.
    private ServerKeyDatabase serverKeyDatabase;

    public SshdSessionFactory getSshdSessionFactory() {
        Objects.requireNonNull(serverKeyDatabase, "serverKeyDatabase");
        File sshDir = generateSshFolder();
        SshdSessionFactory sshdSessionFactory = JGitSshDefaults.builder(serverKeyDatabase)
                .setPreferredAuthentications("publickey")
                .setSshDirectory(sshDir)
                .build(new JGitKeyCache());

        return sshdSessionFactory;
    }

    private File generateSshFolder() {
        String sshFilePath = String.format(SSH_FOLDER, FileUtils.getUserDirectoryPath(), this.sshId, this.sshFileName);
        File sshFile = new File(sshFilePath);
        try {
            if(!sshFile.exists()) {
                log.info("Creating new SSH folder for {}", this.sshId);
                FileUtils.forceMkdirParent(sshFile);
                FileUtils.writeStringToFile(sshFile, this.privateKey, Charset.defaultCharset().toString());
            } else {
                log.info("SSH folder for {} already exists", this.sshId);
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return sshFile.getParentFile();
    }
}
