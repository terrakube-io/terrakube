package io.terrakube.executor.service.workspace;

import io.terrakube.common.credentials.AwsWebIdentity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;

/** Builds the Terraform input using paths that stay valid when a saved plan moves to a fresh executor. */
public final class AwsProviderConfigFiles {
    public static final String DIRECTORY = ".terrakube-aws";
    private AwsProviderConfigFiles() {}

    static Map<String, Object> write(Path workingDirectory, Map<String, AwsWebIdentity> identities) throws IOException {
        Path dir = Files.createDirectory(workingDirectory.resolve(DIRECTORY),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Map<String, Map<String, String>> aliases = new LinkedHashMap<>();
        Map<String, String> defaultConfig = Map.of("shared_config_file", "");
        for (var entry : identities.entrySet()) {
            String tag = entry.getKey();
            AwsWebIdentity identity = entry.getValue();
            if ((!tag.isEmpty() && !tag.matches("[A-Za-z0-9_]+"))
                    || identity.roleArn() == null || !identity.roleArn().matches("arn:[^\\s\\p{Cntrl}]+")
                    || identity.token() == null || identity.token().isBlank()) {
                throw new IOException("Invalid AWS provider credentials");
            }
            String name = tag.isEmpty() ? "default" : "alias-" + tag;
            Path token = writePrivateFile(dir.resolve(name + ".jwt"), identity.token());
            Path config = writePrivateFile(dir.resolve(name + ".config"), "[default]\nrole_arn = "
                    + identity.roleArn() + "\nweb_identity_token_file = " + token.toAbsolutePath() + "\n");
            var reference = Map.of("shared_config_file", workingDirectory.relativize(config).toString());
            if (tag.isEmpty()) {
                defaultConfig = reference;
            } else {
                aliases.put(tag, reference);
            }
        }
        return Map.of("default", defaultConfig, "aliases", aliases);
    }

    private static Path writePrivateFile(Path path, String content) throws IOException {
        Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        return Files.writeString(path, content);
    }
}
