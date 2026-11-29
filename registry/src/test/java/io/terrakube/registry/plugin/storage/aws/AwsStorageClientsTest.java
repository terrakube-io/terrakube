package io.terrakube.registry.plugin.storage.aws;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class AwsStorageClientsTest {

    private static final AwsCredentialsProvider DEFAULT_PROVIDER = mock(AwsCredentialsProvider.class);

    @Test
    void usesDefaultProviderWhenRoleAuthenticationEnabledEvenIfKeysPresent() {
        assertFalse(AwsStorageClients.usesStaticCredentials(true, "AKIA_TEST", "SECRET_TEST"));

        AwsCredentialsProvider provider = AwsStorageClients.credentialsProvider(
                true, "AKIA_TEST", "SECRET_TEST", () -> DEFAULT_PROVIDER);

        assertSame(DEFAULT_PROVIDER, provider);
    }

    @Test
    void usesDefaultProviderWhenStaticKeysAreAbsentOrBlank() {
        assertFalse(AwsStorageClients.usesStaticCredentials(false, null, null));
        assertFalse(AwsStorageClients.usesStaticCredentials(false, "", "   "));

        assertSame(DEFAULT_PROVIDER, AwsStorageClients.credentialsProvider(false, null, null, () -> DEFAULT_PROVIDER));
        assertSame(DEFAULT_PROVIDER, AwsStorageClients.credentialsProvider(false, "", "  ", () -> DEFAULT_PROVIDER));
    }

    @Test
    void usesStaticProviderWhenBothKeysAreConfiguredAndRoleAuthDisabled() {
        assertTrue(AwsStorageClients.usesStaticCredentials(false, "AKIA_TEST", "SECRET_TEST"));

        AwsCredentialsProvider provider = AwsStorageClients.credentialsProvider(
                false, "AKIA_TEST", "SECRET_TEST", () -> {
                    throw new AssertionError("Should not invoke default credentials supplier when static keys are set");
                });

        assertInstanceOf(StaticCredentialsProvider.class, provider);
        AwsCredentials credentials = provider.resolveCredentials();
        assertEquals("AKIA_TEST", credentials.accessKeyId());
        assertEquals("SECRET_TEST", credentials.secretAccessKey());
    }

    @Test
    void failsFastWhenOnlyOneStaticCredentialIsConfigured() {
        assertThrows(IllegalStateException.class,
                () -> AwsStorageClients.credentialsProvider(false, "AKIA_ONLY", "", () -> DEFAULT_PROVIDER));
        assertThrows(IllegalStateException.class,
                () -> AwsStorageClients.credentialsProvider(false, null, "SECRET_ONLY", () -> DEFAULT_PROVIDER));
    }

    @Test
    void resolveRegionUsesConfiguredValueOrFallsBackToDefaultChain() {
        assertEquals(Region.EU_WEST_1,
                AwsStorageClients.resolveRegion(" eu-west-1 ", () -> {
                    throw new AssertionError("Should not invoke default region supplier when region is configured");
                }));

        assertEquals(Region.US_WEST_2,
                AwsStorageClients.resolveRegion("", () -> Region.US_WEST_2));
        assertEquals(Region.US_WEST_2,
                AwsStorageClients.resolveRegion(null, () -> Region.US_WEST_2));
    }

    @Test
    void resolveRegionFailsWithClearMessageWhenDefaultChainHasNoRegion() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> AwsStorageClients.resolveRegion(null, () -> {
                    throw SdkClientException.create("Unable to load region");
                }));
        assertTrue(ex.getMessage().contains("AWS_REGION"));
    }

    @Test
    void resolveEndpointRegionUsesEndpointRegionOrFallsBackToConfiguredAndDefaultRegion() {
        assertEquals(Region.of("auto"),
                AwsStorageClients.resolveEndpointRegion("auto", "us-east-1", () -> Region.US_WEST_2));
        assertEquals(Region.US_EAST_1,
                AwsStorageClients.resolveEndpointRegion("", "us-east-1", () -> Region.US_WEST_2));
        assertEquals(Region.US_WEST_2,
                AwsStorageClients.resolveEndpointRegion(null, null, () -> Region.US_WEST_2));
    }
}
