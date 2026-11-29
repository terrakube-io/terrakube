package io.terrakube.executor.plugin.tfstate.aws;

import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain;

import java.util.function.Supplier;

/**
 * Resolves AWS credentials and region for Executor S3 state/artifact storage.
 *
 * <p>Uses {@link DefaultCredentialsProvider} (which supports EKS IRSA via
 * {@code WebIdentityTokenFileCredentialsProvider}, EKS Pod Identity via
 * {@code ContainerCredentialsProvider}, ECS task roles, EC2 IMDSv2, environment variables, and
 * profiles) whenever role authentication is enabled or static keys are omitted. Static keys are
 * used only when both {@code accessKey} and {@code secretKey} are explicitly configured and role
 * authentication is disabled.
 */
@Slf4j
public final class AwsStorageClients {

    private AwsStorageClients() {
    }

    public static boolean usesStaticCredentials(boolean enableRoleAuthentication, String accessKey, String secretKey) {
        if (enableRoleAuthentication) {
            return false;
        }
        boolean hasAccessKey = accessKey != null && !accessKey.isBlank();
        boolean hasSecretKey = secretKey != null && !secretKey.isBlank();
        if (hasAccessKey != hasSecretKey) {
            throw new IllegalStateException(
                    "Incomplete static AWS credentials: both accessKey and secretKey must be configured, "
                            + "or leave both blank (or enable role authentication) to use the AWS default "
                            + "credential chain (IRSA / EKS Pod Identity)");
        }
        return hasAccessKey;
    }

    public static AwsCredentialsProvider credentialsProvider(
            boolean enableRoleAuthentication, String accessKey, String secretKey) {
        return credentialsProvider(
                enableRoleAuthentication,
                accessKey,
                secretKey,
                () -> DefaultCredentialsProvider.builder().build());
    }

    static AwsCredentialsProvider credentialsProvider(
            boolean enableRoleAuthentication,
            String accessKey,
            String secretKey,
            Supplier<AwsCredentialsProvider> defaultCredentialsSupplier) {
        if (!usesStaticCredentials(enableRoleAuthentication, accessKey, secretKey)) {
            if (enableRoleAuthentication) {
                log.info("Role authentication enabled, using AWS DefaultCredentialsProvider (IRSA / EKS Pod Identity / default credential chain)");
            } else {
                log.info("No static AWS credentials configured, using AWS DefaultCredentialsProvider (IRSA / EKS Pod Identity / default credential chain)");
            }
            return defaultCredentialsSupplier.get();
        }
        log.info("Using configured static AWS credentials");
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey));
    }

    public static Region resolveRegion(String configuredRegion) {
        return resolveRegion(configuredRegion, () -> DefaultAwsRegionProviderChain.builder().build().getRegion());
    }

    static Region resolveRegion(String configuredRegion, Supplier<Region> defaultRegionSupplier) {
        if (configuredRegion != null && !configuredRegion.isBlank()) {
            return Region.of(configuredRegion.trim());
        }
        try {
            Region resolved = defaultRegionSupplier.get();
            if (resolved == null) {
                throw new IllegalStateException(
                        "No AWS region configured and none could be resolved from the environment. "
                                + "Set AwsTerraformStateRegion or AWS_REGION");
            }
            log.info("No AWS region configured, resolved region {} from default AWS region provider chain", resolved);
            return resolved;
        } catch (SdkClientException e) {
            throw new IllegalStateException(
                    "No AWS region configured and none could be resolved from the environment. "
                            + "Set AwsTerraformStateRegion or AWS_REGION",
                    e);
        }
    }

    public static Region resolveEndpointRegion(String configuredEndpointRegion, String configuredRegion) {
        return resolveEndpointRegion(
                configuredEndpointRegion,
                configuredRegion,
                () -> DefaultAwsRegionProviderChain.builder().build().getRegion());
    }

    static Region resolveEndpointRegion(
            String configuredEndpointRegion,
            String configuredRegion,
            Supplier<Region> defaultRegionSupplier) {
        if (configuredEndpointRegion != null && !configuredEndpointRegion.isBlank()) {
            return Region.of(configuredEndpointRegion.trim());
        }
        return resolveRegion(configuredRegion, defaultRegionSupplier);
    }
}
