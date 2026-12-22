package io.terrakube.api.plugin.token.dynamic;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSSigner;

import java.security.interfaces.RSAPublicKey;

/** Supplies an RSA signer, its algorithm and the matching public key for workload identity tokens. */
public interface DynamicCredentialSigner {
    // Custom signers predate the setting and sign with RS512.
    default JWSAlgorithm algorithm() {
        return JWSAlgorithm.RS512;
    }

    JWSSigner signer() throws JOSEException;

    RSAPublicKey publicKey();
}
