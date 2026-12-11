package io.terrakube.api.plugin.provider.publish;

import io.terrakube.api.rs.provider.signingkey.ProviderSigningKey;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderPublishSignatureVerifierTest {

    private static final byte[] DATA = ("a".repeat(64) + "  terraform-provider-x_1.0.0_linux_amd64.zip\n")
            .getBytes(StandardCharsets.US_ASCII);

    private static PgpTestKeys primaryOnly;
    private static PgpTestKeys withSubkey;
    private static PgpTestKeys unregistered;
    private final SignatureVerifier verifier = new SignatureVerifier(new SigningKeyParser());

    @BeforeAll
    static void generate() {
        primaryOnly = PgpTestKeys.rsa("Primary <p@e>");
        withSubkey = PgpTestKeys.rsaWithSigningSubkey("Subkey <s@e>");
        unregistered = PgpTestKeys.rsa("Stranger <x@e>");
    }

    private static ProviderSigningKey registered(PgpTestKeys keys) {
        ProviderSigningKey key = new ProviderSigningKey();
        key.setAsciiArmor(keys.armoredPublicKey());
        key.setKeyId(keys.keyId());
        return key;
    }

    @Test
    void signatureByThePrimaryKeyVerifies() {
        ProviderSigningKey key = registered(primaryOnly);
        SignatureVerifier.Verified verified = verifier.verify(DATA, primaryOnly.sign(DATA), List.of(key), "f.sig");
        assertThat(verified.key()).isSameAs(key);
        assertThat(verified.expired()).isFalse();
    }

    @Test
    void signatureByABoundSigningSubkeyVerifies() {
        assertThat(withSubkey.signingKeyId()).isNotEqualTo(withSubkey.keyId());
        ProviderSigningKey key = registered(withSubkey);
        assertThat(verifier.verify(DATA, withSubkey.sign(DATA), List.of(registered(primaryOnly), key), "f.sig").key())
                .isSameAs(key);
    }

    @Test
    void eitherOfTwoRegisteredKeysVerifies() {
        ProviderSigningKey first = registered(primaryOnly);
        ProviderSigningKey second = registered(withSubkey);
        assertThat(verifier.verify(DATA, primaryOnly.sign(DATA), List.of(first, second), "f.sig").key()).isSameAs(first);
        assertThat(verifier.verify(DATA, withSubkey.sign(DATA), List.of(first, second), "f.sig").key()).isSameAs(second);
    }

    @Test
    void signatureWithAWildcardIssuerIsTriedAgainstEveryKey() {
        ProviderSigningKey first = registered(primaryOnly);
        ProviderSigningKey second = registered(withSubkey);
        byte[] bySubkey = withSubkey.signAnonymously(DATA);
        assertThat(verifier.verify(DATA, bySubkey, List.of(first, second), "f.sig").key()).isSameAs(second);
        assertThat(verifier.verify(DATA, primaryOnly.signAnonymously(DATA), List.of(second, first), "f.sig").key())
                .isSameAs(first);
    }

    @Test
    void signatureWithAWildcardIssuerThatNoKeyVerifiesIsRefused() {
        byte[] signature = unregistered.signAnonymously(DATA);
        List<ProviderSigningKey> keys = List.of(registered(primaryOnly), registered(withSubkey));
        assertThatThrownBy(() -> verifier.verify(DATA, signature, keys, "f.sig"))
                .isInstanceOf(ProviderPublishException.class)
                .hasMessageContaining("names no signing key")
                .extracting("code").isEqualTo("signature_invalid");
        List<ProviderSigningKey> none = List.of();
        assertThatThrownBy(() -> verifier.verify(DATA, signature, none, "f.sig"))
                .extracting("code").isEqualTo("signing_key_unknown");
    }

    @Test
    void signatureByAnUnregisteredKeyNamesThatKey() {
        byte[] signature = unregistered.sign(DATA);
        List<ProviderSigningKey> keys = List.of(registered(primaryOnly));
        assertThatThrownBy(() -> verifier.verify(DATA, signature, keys, "f.sig"))
                .isInstanceOf(ProviderPublishException.class)
                .hasMessageContaining(unregistered.keyId())
                .extracting("code").isEqualTo("signing_key_unknown");
    }

    @Test
    void signatureOverOtherContentIsRefused() {
        byte[] other = "something else".getBytes(StandardCharsets.US_ASCII);
        byte[] signature = primaryOnly.sign(other);
        List<ProviderSigningKey> keys = List.of(registered(primaryOnly));
        assertThatThrownBy(() -> verifier.verify(DATA, signature, keys, "f.sig"))
                .isInstanceOf(ProviderPublishException.class)
                .hasMessageContaining(primaryOnly.keyId())
                .extracting("code").isEqualTo("signature_invalid");
    }

    @Test
    void armoredSignatureIsRefusedWithItsOwnReason() {
        byte[] signature = primaryOnly.signArmored(DATA);
        List<ProviderSigningKey> keys = List.of(registered(primaryOnly));
        assertThatThrownBy(() -> verifier.verify(DATA, signature, keys, "f.sig"))
                .isInstanceOf(ProviderPublishException.class)
                .hasMessageContaining("gpg --detach-sign")
                .extracting("code").isEqualTo("signature_armored");
    }

    @Test
    void bytesThatAreNotASignatureAreRefused() {
        byte[] signature = "not a signature".getBytes(StandardCharsets.US_ASCII);
        List<ProviderSigningKey> keys = List.of(registered(primaryOnly));
        assertThatThrownBy(() -> verifier.verify(DATA, signature, keys, "f.sig"))
                .extracting("code").isEqualTo("signature_invalid");
    }

    @Test
    void keyRevokedAfterRegistrationIsRefused() {
        ProviderSigningKey key = registered(primaryOnly);
        key.setAsciiArmor(primaryOnly.armoredRevokedPublicKey());
        byte[] signature = primaryOnly.sign(DATA);
        List<ProviderSigningKey> keys = List.of(key);
        assertThatThrownBy(() -> verifier.verify(DATA, signature, keys, "f.sig"))
                .isInstanceOf(ProviderPublishException.class)
                .extracting("code").isEqualTo("signing_key_revoked");
    }

    @Test
    void expiredKeyVerifiesWithAWarning() {
        PgpTestKeys expired = PgpTestKeys.rsaExpiring("Old <o@e>", new Date(System.currentTimeMillis() - 10 * 86_400_000L), 86_400);
        assertThat(verifier.verify(DATA, expired.sign(DATA), List.of(registered(expired)), "f.sig").expired()).isTrue();
    }
}
