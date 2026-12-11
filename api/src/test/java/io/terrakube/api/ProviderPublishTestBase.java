package io.terrakube.api;

import io.restassured.response.ValidatableResponse;
import io.terrakube.api.plugin.provider.publish.PgpTestKeys;
import io.terrakube.api.plugin.provider.publish.SigningKeyParser;
import io.terrakube.api.plugin.provider.publish.TestRelease;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.signingkey.ProviderSigningKey;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import static io.restassured.RestAssured.given;

/**
 * Publishing tests: local storage under a temporary home directory (the local storage writes below
 * {@code user.home}), one organization signing key, and helpers to upload release files.
 */
abstract class ProviderPublishTestBase extends ProviderHostedTestBase {

    static PgpTestKeys signer;
    static Path home;
    private static String originalHome;

    @BeforeAll
    static void temporaryHomeAndKey() throws IOException {
        originalHome = System.getProperty("user.home");
        home = Files.createTempDirectory("provider-publish-home");
        System.setProperty("user.home", home.toString());
        if (signer == null) {
            signer = PgpTestKeys.rsa("Simple Releases <releases@simple.example>");
        }
    }

    @AfterAll
    static void restoreHome() throws IOException {
        System.setProperty("user.home", originalHome);
        try (var paths = Files.walk(home)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        }
    }

    /** Registers {@link #signer} in the organization once; later calls reuse it. */
    ProviderSigningKey registeredSigner() throws Exception {
        return signingKeyRepository.findAllByOrganizationId(organization().getId()).stream()
                .filter(key -> signer.keyId().equals(key.getKeyId()))
                .findFirst()
                .orElseGet(() -> register(signer));
    }

    ProviderSigningKey register(PgpTestKeys keys) {
        try {
            SigningKeyParser.ParsedSigningKey parsed = new SigningKeyParser().parse(keys.armoredPublicKey());
            ProviderSigningKey key = new ProviderSigningKey();
            key.setOrganization(organization());
            key.setAsciiArmor(keys.armoredPublicKey());
            key.setKeyId(parsed.keyId());
            key.setFingerprint(parsed.fingerprint());
            key.setAlgorithm(parsed.algorithm());
            key.setIdentity(parsed.identity());
            return signingKeyRepository.saveAndFlush(key);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    String fileUrl(String provider, String version, String fileName) {
        return "/provider/v1/organization/" + ORGANIZATION_NAME + "/provider/" + provider + "/version/" + version
                + "/file/" + fileName;
    }

    ValidatableResponse upload(String token, String provider, String version, String fileName, byte[] content) {
        var request = given();
        if (token != null) {
            request = request.header("Authorization", "Bearer " + token);
        }
        return request.contentType("application/octet-stream").body(content)
                .when().put(fileUrl(provider, version, fileName))
                .then().log().ifValidationFails();
    }

    ValidatableResponse upload(TestRelease release, String fileName) {
        return upload(generatePAT(MANAGER), release.provider, release.version, fileName, release.file(fileName));
    }

    Path stored(Provider provider, String versionId, String fileName) {
        return home.resolve(".terraform-spring-boot/local/providers/" + ORGANIZATION_ID + "/" + provider.getId() + "/"
                + versionId + "/" + fileName);
    }
}
