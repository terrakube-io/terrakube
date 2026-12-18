package io.terrakube.api.plugin.token.dynamic;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSSigner;

import java.security.interfaces.RSAPublicKey;

/** Supplies an RS512 signer and the matching public key for workload identity tokens. */
public interface DynamicCredentialSigner {
    JWSAlgorithm ALGORITHM = JWSAlgorithm.RS512;

    JWSSigner signer() throws JOSEException;

    RSAPublicKey publicKey();
}
