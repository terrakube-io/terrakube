package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EnvelopeCryptoTest {

    @Test
    void encryptAndDecryptRoundTripWith2048BitRsaKey() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();

        String encodedPub = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        var parsedPub = EnvelopeCrypto.parseAndValidateRsaPublicKey(encodedPub);

        String secretJson = "{\"workspaceToken\":\"jwt-1\",\"executorServiceToken\":\"jwt-2\"}";
        EnvelopeCrypto.EncryptedEnvelope envelope = EnvelopeCrypto.encrypt(secretJson, parsedPub);

        assertThat(envelope.encryptedKey()).isNotBlank();
        assertThat(envelope.iv()).isNotBlank();
        assertThat(envelope.ciphertext()).isNotBlank().doesNotContain("jwt-1");

        String decrypted = EnvelopeCrypto.decrypt(envelope, kp.getPrivate());
        assertThat(decrypted).isEqualTo(secretJson);
    }

    @Test
    void parseSupportsPemWrappedPublicKey() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();

        String pem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(kp.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";

        assertThat(EnvelopeCrypto.parseAndValidateRsaPublicKey(pem)).isEqualTo(kp.getPublic());
    }

    @Test
    void rejectsRsaKeySmallerThan2048Bits() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(1024);
        KeyPair kp = kpg.generateKeyPair();

        String encodedPub = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        assertThatThrownBy(() -> EnvelopeCrypto.parseAndValidateRsaPublicKey(encodedPub))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2048");
    }

    @Test
    void rejectsMalformedOrBlankPublicKey() {
        assertThatThrownBy(() -> EnvelopeCrypto.parseAndValidateRsaPublicKey(" "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EnvelopeCrypto.parseAndValidateRsaPublicKey("not-base64-!!"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EnvelopeCrypto.parseAndValidateRsaPublicKey(Base64.getEncoder().encodeToString(new byte[]{1, 2, 3})))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
