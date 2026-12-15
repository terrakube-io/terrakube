package io.terrakube.executor.service.workspace;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.common.credentials.AwsWebIdentity;
import io.terrakube.executor.service.infracost.InfracostEnvSanitizer;
import io.terrakube.executor.service.mode.TerraformJob;
import org.apache.commons.io.FileUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** Builds the Terraform input using paths that stay valid when a saved plan moves to a fresh executor. */
public final class AwsProviderConfigFiles {
    public static final String DIRECTORY = ".terrakube-aws";
    private static final String EMPTY_CONFIG = "empty.config";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AwsProviderConfigFiles() {}

    static void prepare(Path workingDirectory, TerraformJob job) throws IOException {
        Path dir = Files.createDirectory(workingDirectory.resolve(DIRECTORY),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            var identities = job.getAwsProviderIdentities();
            var references = write(workingDirectory, dir, identities);
            Path empty = writePrivateFile(dir.resolve(EMPTY_CONFIG), "");
            Path defaultConfig = identities.containsKey("") ? dir.resolve("default.config") : empty;
            job.getEnvironmentVariables().put("TF_VAR_tfc_aws_dynamic_credentials", MAPPER.writeValueAsString(references));
            job.setAwsProviderDefaultConfig(defaultConfig);
        } catch (IOException | RuntimeException e) {
            try {
                FileUtils.deleteDirectory(dir.toFile());
            } catch (IOException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            throw e;
        }
    }

    /** Apply to the final child environment, after workspace variables and backend settings have been merged. */
    public static HashMap<String, String> terraformEnvironment(TerraformJob job, Map<String, String> source) {
        var env = InfracostEnvSanitizer.sanitizeForTerraform(source);
        applyAwsEnvironment(job, env::put);
        return env;
    }

    public static void applyAwsEnvironment(TerraformJob job, BiConsumer<String, String> setVariable) {
        Path defaultConfig = job.getAwsProviderDefaultConfig();
        if (defaultConfig == null) {
            return;
        }
        // terraform-client removes null entries from the inherited process environment.
        for (String key : List.of("AWS_ACCESS_KEY_ID", "AWS_ACCESS_KEY", "AWS_SECRET_ACCESS_KEY",
                "AWS_SECRET_KEY", "AWS_SESSION_TOKEN", "AWS_SECURITY_TOKEN", "AWS_ROLE_ARN",
                "AWS_WEB_IDENTITY_TOKEN_FILE", "AWS_ROLE_SESSION_NAME", "AWS_PROFILE", "AWS_DEFAULT_PROFILE",
                "AWS_CONTAINER_CREDENTIALS_FULL_URI", "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI",
                "AWS_CONTAINER_AUTHORIZATION_TOKEN", "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE")) {
            setVariable.accept(key, null);
        }
        setVariable.accept("AWS_CONFIG_FILE", defaultConfig.toString());
        setVariable.accept("AWS_SHARED_CREDENTIALS_FILE", defaultConfig.resolveSibling(EMPTY_CONFIG).toString());
        setVariable.accept("AWS_EC2_METADATA_DISABLED", "true");
    }

    private static Map<String, Object> write(Path workingDirectory, Path dir,
            Map<String, AwsWebIdentity> identities) throws IOException {
        Map<String, Map<String, String>> aliases = new LinkedHashMap<>();
        Map<String, String> defaultConfig = Map.of("shared_config_file", "");
        for (var entry : identities.entrySet()) {
            String tag = entry.getKey();
            AwsWebIdentity identity = entry.getValue();
            if ((!tag.isEmpty() && !AwsWebIdentity.isProviderTag(tag))
                    || !AwsWebIdentity.isRoleArn(identity.roleArn())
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
