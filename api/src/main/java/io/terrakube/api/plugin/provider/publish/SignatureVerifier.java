package io.terrakube.api.plugin.provider.publish;

import io.terrakube.api.rs.provider.signingkey.ProviderSigningKey;
import org.bouncycastle.bcpg.KeyIdentifier;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Checks the binary detached signature of a checksums file against the organization's signing keys, as Terraform and
 * OpenTofu will at install time: a signature by the primary key or by a subkey the primary key bound, over these exact
 * bytes. A failed check refuses the upload, so a publisher learns at once instead of at a consumer's {@code init}.
 */
@Component
public class SignatureVerifier {

    private static final String MADE_BY_KEY = " was made by key ";
    private static final byte[] ARMOR_HEADER = "-----BEGIN PGP SIGNATURE-----".getBytes(StandardCharsets.US_ASCII);

    private final SigningKeyParser keyParser;

    public SignatureVerifier(SigningKeyParser keyParser) {
        this.keyParser = keyParser;
    }

    /** The registered key that verified the signature, and whether that key has expired (a warning, not a refusal). */
    public record Verified(ProviderSigningKey key, boolean expired) {
    }

    /**
     * @throws ProviderPublishException 422 {@code signature_armored}, {@code signature_invalid} or
     *                                  {@code signing_key_unknown}
     */
    public Verified verify(byte[] data, byte[] signatureBytes, List<ProviderSigningKey> keys, String fileName) {
        if (startsWith(signatureBytes, ARMOR_HEADER)) {
            throw ProviderPublishException.unprocessable("signature_armored", fileName
                    + " is an ASCII-armored signature. Terraform accepts binary signatures only: sign with "
                    + "gpg --detach-sign (without --armor).", fileName);
        }
        PGPSignature signature = readSignature(signatureBytes, fileName);
        List<KeyIdentifier> issuers = signature.getKeyIdentifiers();
        // A wildcard issuer names no key and matches every one, so each candidate is tried until one verifies.
        boolean anonymous = issuers.stream().anyMatch(KeyIdentifier::isWildcard);
        boolean candidates = false;
        for (ProviderSigningKey key : keys) {
            PGPPublicKeyRing ring = readRing(key);
            for (PGPPublicKey signer : findSigners(ring, issuers)) {
                if (!anonymous || checks(signature, signer, data)) {
                    return verifyWith(key, ring, signer, signature, data, fileName);
                }
                candidates = true;
            }
        }
        if (candidates) {
            throw ProviderPublishException.unprocessable("signature_invalid", fileName + " names no signing key, and "
                    + "no signing key of this organization verifies it against the checksums file. Sign the checksums "
                    + "file you uploaded with a registered key, without changing it afterwards.", fileName);
        }
        throw ProviderPublishException.unprocessable("signing_key_unknown", fileName + MADE_BY_KEY
                + describe(issuers) + ", which is not a signing key of this organization. Register its public key "
                + "first.", fileName);
    }

    /** A stored key that no longer parses cannot have made the signature, so it is skipped. */
    private PGPPublicKeyRing readRing(ProviderSigningKey key) {
        try {
            return keyParser.read(key.getAsciiArmor()).keyRing();
        } catch (SigningKeyException _) {
            return null;
        }
    }

    private static Verified verifyWith(ProviderSigningKey key, PGPPublicKeyRing ring, PGPPublicKey signer,
                                       PGPSignature signature, byte[] data, String fileName) {
        if (ring.getPublicKey().hasRevocation()) {
            throw ProviderPublishException.unprocessable("signing_key_revoked", fileName + MADE_BY_KEY
                    + key.getKeyId() + ", which has been revoked. Sign with a key that is not revoked.", fileName);
        }
        if (!checks(signature, signer, data)) {
            throw ProviderPublishException.unprocessable("signature_invalid", fileName
                    + MADE_BY_KEY + key.getKeyId() + " but does not match the checksums file. Sign the "
                    + "checksums file you uploaded, without changing it afterwards.", fileName);
        }
        return new Verified(key, isExpired(ring.getPublicKey()) || (!signer.isMasterKey() && isExpired(signer)));
    }

    private static PGPSignature readSignature(byte[] bytes, String fileName) {
        try {
            Object object = new BcPGPObjectFactory(bytes).nextObject();
            if (object instanceof PGPSignatureList list && !list.isEmpty()) {
                PGPSignature signature = list.get(0);
                int type = signature.getSignatureType();
                if (type == PGPSignature.BINARY_DOCUMENT || type == PGPSignature.CANONICAL_TEXT_DOCUMENT) {
                    return signature;
                }
            }
        } catch (IOException | RuntimeException _) {
            // fall through: not a readable signature
        }
        throw ProviderPublishException.unprocessable("signature_invalid", fileName
                + " is not an OpenPGP detached signature. Create it with gpg --detach-sign.", fileName);
    }

    /**
     * The primary key and the subkeys the primary key bound that the signature names as its issuer, in ring order;
     * empty for a ring that could not be read.
     */
    private static List<PGPPublicKey> findSigners(PGPPublicKeyRing ring, List<KeyIdentifier> issuers) {
        List<PGPPublicKey> signers = new ArrayList<>();
        if (ring == null) {
            return signers;
        }
        PGPPublicKey primary = ring.getPublicKey();
        for (Iterator<PGPPublicKey> it = ring.getPublicKeys(); it.hasNext(); ) {
            PGPPublicKey candidate = it.next();
            KeyIdentifier identifier = candidate.getKeyIdentifier();
            boolean named = issuers.stream().anyMatch(issuer -> issuer.matches(identifier));
            boolean usable = named && SigningKeyParser.algorithmName(candidate.getAlgorithm()) != null
                    && (candidate.isMasterKey() || (!candidate.hasRevocation() && isBound(primary, candidate)));
            if (usable) {
                signers.add(candidate);
            }
        }
        return signers;
    }

    private static boolean isBound(PGPPublicKey primary, PGPPublicKey subkey) {
        for (Iterator<PGPSignature> it = subkey.getSignaturesOfType(PGPSignature.SUBKEY_BINDING); it.hasNext(); ) {
            PGPSignature binding = it.next();
            try {
                binding.init(new BcPGPContentVerifierBuilderProvider(), primary);
                if (binding.verifyCertification(primary, subkey)) {
                    return true;
                }
            } catch (PGPException | RuntimeException _) {
                // not a valid binding; try the next one
            }
        }
        return false;
    }

    private static boolean checks(PGPSignature signature, PGPPublicKey signer, byte[] data) {
        try {
            signature.init(new BcPGPContentVerifierBuilderProvider(), signer);
            signature.update(data);
            return signature.verify();
        } catch (PGPException | RuntimeException _) {
            return false;
        }
    }

    private static boolean isExpired(PGPPublicKey key) {
        long validSeconds = key.getValidSeconds();
        return validSeconds > 0
                && key.getCreationTime().toInstant().plusSeconds(validSeconds).isBefore(Instant.now());
    }

    private static String describe(List<KeyIdentifier> issuers) {
        Set<String> ids = new LinkedHashSet<>();
        for (KeyIdentifier issuer : issuers) {
            if (!issuer.isWildcard()) {
                ids.add(SigningKeyParser.keyId(issuer.getKeyId()));
            }
        }
        return ids.isEmpty() ? "(unknown)" : String.join(", ", new ArrayList<>(ids));
    }

    private static boolean startsWith(byte[] bytes, byte[] prefix) {
        int start = 0;
        while (start < bytes.length && Character.isWhitespace(bytes[start])) {
            start++;
        }
        if (bytes.length - start < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[start + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }
}
