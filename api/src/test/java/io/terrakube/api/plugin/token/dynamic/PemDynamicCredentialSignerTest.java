package io.terrakube.api.plugin.token.dynamic;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PemDynamicCredentialSignerTest {

    @TempDir
    Path directory;

    @Test
    void existingPkcs8PemKeysStillSignVerifiableRs512Tokens() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var keys = generator.generateKeyPair();
        var encoder = Base64.getMimeEncoder(64, new byte[]{'\r', '\n'});
        Path privateKey = directory.resolve("private.pem");
        Path publicKey = directory.resolve("public.pem");
        Files.writeString(privateKey, "-----BEGIN PRIVATE KEY-----\r\n"
                + encoder.encodeToString(keys.getPrivate().getEncoded()) + "\r\n-----END PRIVATE KEY-----\r\n");
        Files.writeString(publicKey, "-----BEGIN PUBLIC KEY-----\r\n"
                + encoder.encodeToString(keys.getPublic().getEncoded()) + "\r\n-----END PUBLIC KEY-----\r\n");
        var provider = new PemDynamicCredentialSigner(publicKey.toString(), privateKey.toString());
        var jwt = new SignedJWT(new JWSHeader(provider.algorithm()),
                new JWTClaimsSet.Builder().subject("workspace").build());
        jwt.sign(provider.signer());
        assertThat(jwt.verify(new RSASSAVerifier(provider.publicKey()))).isTrue();
        assertThat(provider.publicKey().getEncoded()).isEqualTo(keys.getPublic().getEncoded());
        assertThat(provider.algorithm()).isEqualTo(JWSAlgorithm.RS512);
    }

    @Test
    void missingConfigurationAllowsDiscoveryButRefusesSigning() {
        var provider = new PemDynamicCredentialSigner("", "");
        assertThat(provider.publicKey()).isNull();
        assertThatThrownBy(provider::signer).isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("PrivateKeyPath is not set");
    }

    @Test
    void unreadablePublicKeyPreservesDiscoveryButPrivateKeyFailureRefusesSigning() {
        var provider = new PemDynamicCredentialSigner(directory.resolve("public.pem").toString(),
                directory.resolve("private.pem").toString());
        assertThatThrownBy(provider::signer).isInstanceOf(DynamicCredentialsException.class)
                .hasMessageContaining("Could not load");
        assertThat(provider.publicKey()).isNull();
    }
}
