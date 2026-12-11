package io.terrakube.api.plugin.token.dynamic;

import com.nimbusds.jose.jwk.RSAKey;
import lombok.Getter;
import lombok.Setter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.interfaces.RSAPublicKey;
import java.util.List;

@RestController
@RequestMapping("/.well-known/jwks")
public class JwksController {

    @Autowired
    DynamicCredentialSigner signingProvider;

    @Value("${io.terrakube.dynamic.credentials.kid}")
    String kid;

    private volatile JwkData jwkData;

    @GetMapping(produces = "application/json")
    public ResponseEntity<JwkData> jwksEndpoint() {
        JwkData data = jwkData;
        if (data == null) {
            data = getJwkData();
            jwkData = data;
        }
        return ResponseEntity.ok(data);
    }

    private JwkData getJwkData() {
        RSAPublicKey publicKey = signingProvider.publicKey();
        if (publicKey == null) {
            return new JwkData();
        }

        RSAKey rsa = new RSAKey.Builder(publicKey).build();
        JwkElement jwkElement = new JwkElement();
        jwkElement.setKty("RSA");
        jwkElement.setN(rsa.getModulus().toString());
        jwkElement.setE(rsa.getPublicExponent().toString());
        jwkElement.setKid(kid);
        jwkElement.setUse("sig");
        jwkElement.setAlg(DynamicCredentialSigner.ALGORITHM.getName());

        JwkData jwkData = new JwkData();
        jwkData.setKeys(List.of(jwkElement));
        return jwkData;
    }
}

@Getter
@Setter
class JwkData {
    List<JwkElement> keys;
}

@Getter
@Setter
class JwkElement {

    private String kty;
    private String use;
    private String n;
    private String e;
    private String kid;
    private String alg;
}
