package io.terrakube.api;

import io.terrakube.api.plugin.provider.publish.PgpTestKeys;
import io.terrakube.api.rs.provider.event.ProviderPublishAction;
import io.terrakube.api.rs.provider.implementation.Version;
import io.terrakube.api.rs.provider.signingkey.ProviderSigningKey;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.matchesPattern;

class ProviderSigningKeyTest extends ProviderHostedTestBase {

    private static PgpTestKeys key;

    @BeforeAll
    static void generate() {
        key = PgpTestKeys.rsa("Simple Releases <releases@simple.example>");
    }

    private String keysPath() {
        return "/api/v1/organization/" + ORGANIZATION_ID + "/providerSigningKey";
    }

    private static String createBody(String armor, String description) {
        return "{\"data\":{\"type\":\"provider_signing_key\",\"attributes\":{\"asciiArmor\":"
                + quote(armor) + ",\"description\":" + quote(description) + "}}}";
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    private String register(PgpTestKeys keys) {
        return jsonApi(generatePAT(MANAGER), "POST", keysPath(), createBody(keys.armoredPublicKey(), "CI key"))
                .statusCode(HttpStatus.CREATED.value())
                .extract().path("data.id");
    }

    @Test
    void managerRegistersListsDescribesAndDeletesAKey() {
        PgpTestKeys own = PgpTestKeys.rsa("Lifecycle <lifecycle@simple.example>");
        String id = jsonApi(generatePAT(MANAGER), "POST", keysPath(), createBody(own.armoredPublicKey(), "CI key"))
                .statusCode(HttpStatus.CREATED.value())
                .body("data.attributes.keyId", equalTo(own.keyId()))
                .body("data.attributes.fingerprint", matchesPattern("[0-9A-F]{40}"))
                .body("data.attributes.algorithm", equalTo("RSA"))
                .body("data.attributes.identity", equalTo("Lifecycle <lifecycle@simple.example>"))
                .body("data.attributes.createdBy", equalTo("test@terrakube.io"))
                .extract().path("data.id");

        jsonApi(generatePAT(VIEWER), "GET", keysPath(), null)
                .statusCode(HttpStatus.OK.value())
                .body("data.id", hasItem(id));
        jsonApi(generatePAT(MANAGER), "PATCH", keysPath() + "/" + id,
                "{\"data\":{\"type\":\"provider_signing_key\",\"id\":\"" + id + "\",\"attributes\":{\"description\":\"Release key\"}}}")
                .statusCode(HttpStatus.NO_CONTENT.value());
        jsonApi(generatePAT(MANAGER), "PATCH", keysPath() + "/" + id,
                "{\"data\":{\"type\":\"provider_signing_key\",\"id\":\"" + id + "\",\"attributes\":{\"asciiArmor\":"
                        + quote(key.armoredPublicKey()) + "}}}")
                .statusCode(HttpStatus.FORBIDDEN.value());
        jsonApi(generatePAT(MANAGER), "DELETE", keysPath() + "/" + id, null).statusCode(HttpStatus.NO_CONTENT.value());

        assertThat(signingKeyRepository.findById(UUID.fromString(id))).isEmpty();
        await().untilAsserted(() -> assertThat(eventRepository.findAll())
                .filteredOn(event -> ("key " + own.keyId()).equals(event.getDetail()))
                .extracting("action")
                .containsExactlyInAnyOrder(ProviderPublishAction.signing_key_added, ProviderPublishAction.signing_key_deleted));
    }

    @Test
    void memberWithoutManageProvidersCannotWrite() {
        jsonApi(generatePAT(VIEWER), "POST", keysPath(), createBody(PgpTestKeys.rsa("V <v@e>").armoredPublicKey(), "x"))
                .statusCode(HttpStatus.FORBIDDEN.value());
        String id = register(PgpTestKeys.rsa("Readonly <r@simple.example>"));
        jsonApi(generatePAT(VIEWER), "DELETE", keysPath() + "/" + id, null).statusCode(HttpStatus.FORBIDDEN.value());
        jsonApi(generatePAT("FAKE_DEVELOPERS"), "GET", keysPath(), null).statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void derivedFieldsCannotBeSupplied() {
        jsonApi(generatePAT(MANAGER), "POST", keysPath(),
                "{\"data\":{\"type\":\"provider_signing_key\",\"attributes\":{\"asciiArmor\":"
                        + quote(PgpTestKeys.rsa("D <d@e>").armoredPublicKey()) + ",\"keyId\":\"0000000000000000\"}}}")
                .statusCode(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void privateKeyIsRefusedAndSaysSo() {
        jsonApi(generatePAT(MANAGER), "POST", keysPath(), createBody(key.armoredSecretKey(), "oops"))
                .statusCode(HttpStatus.BAD_REQUEST.value())
                .body("errors[0].detail", containsString("A private key was submitted"));
        jsonApi(generatePAT(MANAGER), "POST", keysPath(), createBody("not a key", "oops"))
                .statusCode(HttpStatus.BAD_REQUEST.value())
                .body("errors[0].detail", containsString("not an ASCII-armored OpenPGP public key"));
    }

    @Test
    void sameKeyCannotBeRegisteredTwice() {
        PgpTestKeys twice = PgpTestKeys.rsa("Twice <t@simple.example>");
        register(twice);
        jsonApi(generatePAT(MANAGER), "POST", keysPath(), createBody(twice.armoredPublicKey(), "again"))
                .statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].detail", containsString(twice.keyId()));
    }

    @Test
    void keyInUseCannotBeDeleted() {
        String id = register(PgpTestKeys.rsa("In use <u@simple.example>"));
        ProviderSigningKey stored = signingKeyRepository.findById(UUID.fromString(id)).orElseThrow();
        Version version = version(hostedProvider(), "1.0.0");
        version.setSigningKey(stored);
        versionRepository.saveAndFlush(version);

        jsonApi(generatePAT(MANAGER), "DELETE", keysPath() + "/" + id, null)
                .statusCode(HttpStatus.CONFLICT.value())
                .body("errors[0].detail", containsString(version.getProvider().getName() + " 1.0.0"));
        assertThat(signingKeyRepository.findById(UUID.fromString(id))).isPresent();
    }
}
