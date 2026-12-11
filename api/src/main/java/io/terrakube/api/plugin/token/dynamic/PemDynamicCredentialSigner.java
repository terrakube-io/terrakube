package io.terrakube.api.plugin.token.dynamic;

import com.nimbusds.jose.JOSEException;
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
import java.util.Base64;

@Slf4j
public class PemDynamicCredentialSigner implements DynamicCredentialSigner {

    private final String publicKeyPath;
    private final String privateKeyPath;

    public PemDynamicCredentialSigner(String publicKeyPath, String privateKeyPath) {
        this.publicKeyPath = publicKeyPath;
        this.privateKeyPath = privateKeyPath;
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
    public RSAPublicKey publicKey() {
        if (publicKeyPath.isBlank()) {
            return null;
        }
        try {
            var keySpec = new X509EncodedKeySpec(readPem(publicKeyPath, "PUBLIC KEY"));
            return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(keySpec);
        } catch (IOException e) {
            // Preserve discovery for PEM installations that do not use dynamic credentials.
            log.warn("Could not read the dynamic credentials public key; publishing an empty key set");
            return null;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new DynamicCredentialsException("Could not load the dynamic credentials public key", e);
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
