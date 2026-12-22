package io.terrakube.api.plugin.token.dynamic;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.function.LongSupplier;

@Slf4j
public class PemDynamicCredentialSigner implements DynamicCredentialSigner {

    private static final long FAILURE_CACHE_NANOS = Duration.ofSeconds(10).toNanos();
    private final String publicKeyPath;
    private final String privateKeyPath;
    private final JWSAlgorithm algorithm;
    private final LongSupplier nanoTime;
    private PublicKeyFailure publicKeyFailure;

    // A null exception preserves the empty-JWKS response for unreadable files.
    private record PublicKeyFailure(DynamicCredentialsException exception, long recordedAt) {}

    public PemDynamicCredentialSigner(String publicKeyPath, String privateKeyPath) {
        this(publicKeyPath, privateKeyPath, JWSAlgorithm.RS512);
    }

    public PemDynamicCredentialSigner(String publicKeyPath, String privateKeyPath, JWSAlgorithm algorithm) {
        this(publicKeyPath, privateKeyPath, algorithm, System::nanoTime);
    }

    PemDynamicCredentialSigner(String publicKeyPath, String privateKeyPath, LongSupplier nanoTime) {
        this(publicKeyPath, privateKeyPath, JWSAlgorithm.RS512, nanoTime);
    }

    PemDynamicCredentialSigner(String publicKeyPath, String privateKeyPath, JWSAlgorithm algorithm,
            LongSupplier nanoTime) {
        this.publicKeyPath = publicKeyPath;
        this.privateKeyPath = privateKeyPath;
        this.algorithm = algorithm;
        this.nanoTime = nanoTime;
    }

    @Override
    public JWSAlgorithm algorithm() {
        return algorithm;
    }

    @Override
    public JWSSigner signer() throws JOSEException {
        if (privateKeyPath.isBlank()) {
            throw new DynamicCredentialsException("DynamicCredentialPrivateKeyPath is not set");
        }
        try {
            var keySpec = new PKCS8EncodedKeySpec(readPem(privateKeyPath, "PRIVATE KEY"));
            return new RSASSASigner(KeyFactory.getInstance("RSA").generatePrivate(keySpec));
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            throw new DynamicCredentialsException("Could not load the dynamic credentials private key", e);
        }
    }

    @Override
    public synchronized RSAPublicKey publicKey() {
        if (publicKeyPath.isBlank()) {
            return null;
        }
        // Serialize the local read/parse so concurrent requests also share the failure and its log.
        if (publicKeyFailure != null
                && nanoTime.getAsLong() - publicKeyFailure.recordedAt() < FAILURE_CACHE_NANOS) {
            if (publicKeyFailure.exception() != null) {
                throw publicKeyFailure.exception();
            }
            return null;
        }
        try {
            var keySpec = new X509EncodedKeySpec(readPem(publicKeyPath, "PUBLIC KEY"));
            var key = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(keySpec);
            publicKeyFailure = null;
            return key;
        } catch (IOException e) {
            // Preserve discovery for PEM installations that do not use dynamic credentials.
            publicKeyFailure = new PublicKeyFailure(null, nanoTime.getAsLong());
            log.warn("Could not read the dynamic credentials public key; publishing an empty key set");
            return null;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            var failure = new DynamicCredentialsException("Could not load the dynamic credentials public key", e);
            publicKeyFailure = new PublicKeyFailure(failure, nanoTime.getAsLong());
            // Do not log parser exceptions, paths, or PEM contents.
            log.error("Could not load the dynamic credentials public key; check the PEM format and RSA key");
            throw failure;
        }
    }

    private static byte[] readPem(String path, String type) throws IOException {
        String key = Files.readString(Path.of(path))
                .replace("-----BEGIN " + type + "-----", "")
                .replace("-----END " + type + "-----", "")
                .replaceAll("\\s", "");
        return Base64.getDecoder().decode(key);
    }
}
