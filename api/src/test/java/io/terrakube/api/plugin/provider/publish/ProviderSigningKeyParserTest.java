package io.terrakube.api.plugin.provider.publish;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderSigningKeyParserTest {

    private static PgpTestKeys key;
    private final SigningKeyParser parser = new SigningKeyParser();

    @BeforeAll
    static void generate() {
        key = PgpTestKeys.rsa("Acme Releases <releases@acme.example>");
    }

    @Test
    void rsaPublicKeyYieldsDerivedFields() throws Exception {
        SigningKeyParser.ParsedSigningKey parsed = parser.parse(key.armoredPublicKey());

        assertThat(parsed.keyId()).isEqualTo(key.keyId()).hasSize(16).matches("[0-9A-F]{16}");
        assertThat(parsed.fingerprint()).hasSize(40).matches("[0-9A-F]{40}").endsWith(parsed.keyId());
        assertThat(parsed.algorithm()).isEqualTo("RSA");
        assertThat(parsed.identity()).isEqualTo("Acme Releases <releases@acme.example>");
        assertThat(parsed.expiresAt()).isNull();
    }

    @Test
    void textAroundTheBlockIsAccepted() throws Exception {
        assertThat(parser.parse("pasted from a mail:\n" + key.armoredPublicKey() + "\n-- \nsignature").keyId())
                .isEqualTo(key.keyId());
    }

    @Test
    void expiryIsDerived() throws Exception {
        Date created = new Date(1_700_000_000_000L);
        PgpTestKeys expiring = PgpTestKeys.rsaExpiring("Expiring <e@acme.example>", created, 86_400);

        assertThat(parser.parse(expiring.armoredPublicKey()).expiresAt())
                .isEqualTo(Instant.ofEpochSecond(created.getTime() / 1000 + 86_400L));
    }

    @Test
    void privateKeyIsRefusedWithItsOwnReason() {
        assertThatThrownBy(() -> parser.parse(key.armoredSecretKey()))
                .isInstanceOf(SigningKeyException.class)
                .hasMessageContaining("private key was submitted")
                .extracting("reason").isEqualTo(SigningKeyException.Reason.PRIVATE_KEY);
    }

    @Test
    void twoKeyRingsAreRefused() {
        String two = key.armoredPublicKey() + "\n" + PgpTestKeys.rsa("Other <o@acme.example>").armoredPublicKey();
        assertThatThrownBy(() -> parser.parse(two))
                .extracting("reason").isEqualTo(SigningKeyException.Reason.MULTIPLE_KEYS);
    }

    @Test
    void textThatIsNotAKeyIsRefused() {
        assertThatThrownBy(() -> parser.parse("ssh-rsa AAAAB3NzaC1yc2E user@host"))
                .extracting("reason").isEqualTo(SigningKeyException.Reason.NOT_A_PUBLIC_KEY);
        String notBase64 = """
                -----BEGIN PGP PUBLIC KEY BLOCK-----

                not base64 at all
                -----END PGP PUBLIC KEY BLOCK-----""";
        assertThatThrownBy(() -> parser.parse(notBase64))
                .extracting("reason").isEqualTo(SigningKeyException.Reason.NOT_A_PUBLIC_KEY);
    }

    @Test
    void revokedKeyIsRefused() {
        assertThatThrownBy(() -> parser.parse(key.armoredRevokedPublicKey()))
                .extracting("reason").isEqualTo(SigningKeyException.Reason.REVOKED);
    }

    @Test
    void emptyInputIsRefused() {
        assertThatThrownBy(() -> parser.parse("  "))
                .extracting("reason").isEqualTo(SigningKeyException.Reason.EMPTY);
    }

    @Test
    void oversizedArmorIsRefused() {
        String huge = key.armoredPublicKey() + " ".repeat(SigningKeyParser.MAX_ARMOR_LENGTH);
        assertThatThrownBy(() -> parser.parse(huge))
                .extracting("reason").isEqualTo(SigningKeyException.Reason.TOO_LARGE);
    }

    @Test
    void onlyRsaAndDsaAreAccepted() {
        assertThat(SigningKeyParser.algorithmName(1)).isEqualTo("RSA");
        assertThat(SigningKeyParser.algorithmName(3)).isEqualTo("RSA");
        assertThat(SigningKeyParser.algorithmName(17)).isEqualTo("DSA");
        assertThat(SigningKeyParser.algorithmName(19)).isNull(); // ECDSA
        assertThat(SigningKeyParser.algorithmName(22)).isNull(); // EdDSA (legacy)
        assertThat(SigningKeyParser.algorithmName(27)).isNull(); // Ed25519
    }
}
