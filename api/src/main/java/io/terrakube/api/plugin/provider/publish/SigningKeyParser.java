package io.terrakube.api.plugin.provider.publish;

import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Reads an ASCII-armored OpenPGP public key, as {@code gpg --armor --export} writes it, and derives what Terrakube
 * stores and shows about it. Exactly one public key ring is accepted. A private key block is refused with its own
 * reason so that a user who pasted the wrong block learns that it was not stored.
 *
 * <p>Only RSA and DSA primary keys are accepted: they are the algorithms the public provider registry documents.
 * Whether Terraform and OpenTofu accept other algorithms is open (research O2).
 */
@Component
public class SigningKeyParser {

    /** Largest armor accepted, in characters. A typical 4096-bit RSA key is under 4 KiB. */
    public static final int MAX_ARMOR_LENGTH = 256 * 1024;

    private static final String PUBLIC_BLOCK = "-----BEGIN PGP PUBLIC KEY BLOCK-----";
    private static final String PRIVATE_BLOCK = "-----BEGIN PGP PRIVATE KEY BLOCK-----";
    private static final int MAX_IDENTITY = 512;

    public record ParsedSigningKey(String keyId, String fingerprint, String algorithm, String identity,
                                   Instant expiresAt, PGPPublicKeyRing keyRing) {
    }

    public ParsedSigningKey parse(String asciiArmor) throws SigningKeyException {
        ParsedSigningKey parsed = read(asciiArmor);
        if (parsed.keyRing().getPublicKey().hasRevocation()) {
            throw new SigningKeyException(SigningKeyException.Reason.REVOKED,
                    "Key " + parsed.keyId() + " carries a revocation signature and cannot be registered.");
        }
        return parsed;
    }

    /** Like {@link #parse} without the registration-only rules: a registered key revoked later is still read. */
    ParsedSigningKey read(String asciiArmor) throws SigningKeyException {
        if (asciiArmor == null || asciiArmor.isBlank()) {
            throw new SigningKeyException(SigningKeyException.Reason.EMPTY, "No public key was submitted.");
        }
        if (asciiArmor.length() > MAX_ARMOR_LENGTH) {
            throw new SigningKeyException(SigningKeyException.Reason.TOO_LARGE,
                    "The key is " + asciiArmor.length() + " characters long; the limit is " + MAX_ARMOR_LENGTH + ".");
        }
        if (asciiArmor.contains(PRIVATE_BLOCK)) {
            throw privateKey();
        }
        int blocks = asciiArmor.split(PUBLIC_BLOCK, -1).length - 1;
        if (blocks == 0) {
            throw notAPublicKey();
        }
        if (blocks > 1) {
            // The decoder reads the first armored block only; a second one would be dropped without a word.
            throw multipleKeys(blocks);
        }
        PGPPublicKeyRing ring = readSingleRing(asciiArmor);
        PGPPublicKey primary = ring.getPublicKey();
        String algorithm = algorithmName(primary.getAlgorithm());
        if (algorithm == null) {
            throw new SigningKeyException(SigningKeyException.Reason.UNSUPPORTED_ALGORITHM,
                    "The key uses OpenPGP algorithm " + primary.getAlgorithm()
                            + "; only RSA and DSA signing keys are accepted.");
        }
        return new ParsedSigningKey(keyId(primary.getKeyID()), fingerprint(primary), algorithm, identity(primary),
                expiry(primary), ring);
    }

    /** The long key id in the form Terraform and the registry protocol use: 16 uppercase hex characters. */
    public static String keyId(long keyId) {
        return String.format(Locale.ROOT, "%016X", keyId);
    }

    /** RSA or DSA, or {@code null} for any algorithm that is not accepted. */
    static String algorithmName(int algorithm) {
        return switch (algorithm) {
            case PublicKeyAlgorithmTags.RSA_GENERAL, PublicKeyAlgorithmTags.RSA_SIGN -> "RSA";
            case PublicKeyAlgorithmTags.DSA -> "DSA";
            default -> null;
        };
    }

    private PGPPublicKeyRing readSingleRing(String asciiArmor) throws SigningKeyException {
        List<PGPPublicKeyRing> rings = new ArrayList<>();
        try (InputStream decoded = PGPUtil.getDecoderStream(
                new ByteArrayInputStream(asciiArmor.getBytes(StandardCharsets.UTF_8)))) {
            BcPGPObjectFactory factory = new BcPGPObjectFactory(decoded);
            Object object;
            while ((object = factory.nextObject()) != null) {
                if (object instanceof PGPSecretKeyRing) {
                    throw privateKey();
                }
                if (!(object instanceof PGPPublicKeyRing ring)) {
                    throw notAPublicKey();
                }
                rings.add(ring);
            }
        } catch (IOException | RuntimeException _) {
            throw notAPublicKey();
        }
        if (rings.isEmpty()) {
            throw notAPublicKey();
        }
        if (rings.size() > 1) {
            throw multipleKeys(rings.size());
        }
        return rings.getFirst();
    }

    private static String fingerprint(PGPPublicKey key) {
        return HexFormat.of().withUpperCase().formatHex(key.getFingerprint());
    }

    private static String identity(PGPPublicKey key) {
        Iterator<String> userIds = key.getUserIDs();
        if (!userIds.hasNext()) {
            return null;
        }
        String identity = userIds.next();
        return identity.length() <= MAX_IDENTITY ? identity : identity.substring(0, MAX_IDENTITY);
    }

    private static Instant expiry(PGPPublicKey key) {
        long validSeconds = key.getValidSeconds();
        return validSeconds <= 0 ? null : key.getCreationTime().toInstant().plusSeconds(validSeconds);
    }

    private static SigningKeyException multipleKeys(int count) {
        return new SigningKeyException(SigningKeyException.Reason.MULTIPLE_KEYS,
                "The text holds " + count + " keys; register one key at a time.");
    }

    private static SigningKeyException privateKey() {
        return new SigningKeyException(SigningKeyException.Reason.PRIVATE_KEY,
                "A private key was submitted. It was not stored. Submit the public key only "
                        + "(gpg --armor --export followed by the key id), and keep the private key secret.");
    }

    private static SigningKeyException notAPublicKey() {
        return new SigningKeyException(SigningKeyException.Reason.NOT_A_PUBLIC_KEY,
                "This is not an ASCII-armored OpenPGP public key. Export it with gpg --armor --export followed by the key id.");
    }
}
