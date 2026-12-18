package io.terrakube.api.plugin.provider.publish;

import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator;
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPPrivateKey;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSecretKey;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.operator.PGPDigestCalculator;
import org.bouncycastle.openpgp.operator.bc.BcPBESecretKeyDecryptorBuilder;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.bc.BcPGPDigestCalculatorProvider;
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyPair;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Date;
import java.util.Iterator;

/**
 * Generates throw-away OpenPGP keys for tests and signs with them like {@code gpg --detach-sign} does. 2048-bit RSA
 * keeps generation fast; nothing here is meant to be secure.
 */
public final class PgpTestKeys {

    private final PGPSecretKeyRing secretRing;
    private final PGPPublicKeyRing publicRing;

    private PgpTestKeys(PGPSecretKeyRing secretRing, PGPPublicKeyRing publicRing) {
        this.secretRing = secretRing;
        this.publicRing = publicRing;
    }

    /** An RSA key that may sign, with no expiry and no subkey. */
    public static PgpTestKeys rsa(String identity) {
        return generate(identity, 0, false, new Date());
    }

    /** An RSA certify-only primary key with an RSA signing subkey. */
    public static PgpTestKeys rsaWithSigningSubkey(String identity) {
        return generate(identity, 0, true, new Date());
    }

    /** An RSA key created at {@code created} that expires {@code validSeconds} later. */
    public static PgpTestKeys rsaExpiring(String identity, Date created, long validSeconds) {
        return generate(identity, validSeconds, false, created);
    }

    private static PgpTestKeys generate(String identity, long validSeconds, boolean signingSubkey, Date created) {
        try {
            PGPKeyPair primary = rsaPair(created);
            PGPSignatureSubpacketGenerator primaryPackets = new PGPSignatureSubpacketGenerator();
            primaryPackets.setKeyFlags(true, signingSubkey ? KeyFlags.CERTIFY_OTHER
                    : KeyFlags.CERTIFY_OTHER | KeyFlags.SIGN_DATA);
            if (validSeconds > 0) {
                primaryPackets.setKeyExpirationTime(true, validSeconds);
            }
            PGPDigestCalculator sha1 = new BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA1);
            PGPKeyRingGenerator generator = new PGPKeyRingGenerator(PGPSignature.POSITIVE_CERTIFICATION, primary,
                    identity, sha1, primaryPackets.generate(), null,
                    new BcPGPContentSignerBuilder(PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA256), null);
            if (signingSubkey) {
                PGPSignatureSubpacketGenerator subPackets = new PGPSignatureSubpacketGenerator();
                subPackets.setKeyFlags(true, KeyFlags.SIGN_DATA);
                generator.addSubKey(rsaPair(created), subPackets.generate(), null,
                        new BcPGPContentSignerBuilder(PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA256));
            }
            return new PgpTestKeys(generator.generateSecretKeyRing(), generator.generatePublicKeyRing());
        } catch (PGPException e) {
            throw new IllegalStateException(e);
        }
    }

    private static PGPKeyPair rsaPair(Date created) throws PGPException {
        RSAKeyPairGenerator generator = new RSAKeyPairGenerator();
        generator.init(new RSAKeyGenerationParameters(BigInteger.valueOf(0x10001), new SecureRandom(), 2048, 12));
        return new BcPGPKeyPair(PublicKeyAlgorithmTags.RSA_GENERAL, generator.generateKeyPair(), created);
    }

    public PGPPublicKeyRing publicRing() {
        return publicRing;
    }

    /** The primary key id as 16 uppercase hex characters. */
    public String keyId() {
        return SigningKeyParser.keyId(publicRing.getPublicKey().getKeyID());
    }

    /** The id of the key that {@link #sign} uses: the signing subkey if there is one, else the primary key. */
    public String signingKeyId() {
        return SigningKeyParser.keyId(signingSecretKey().getKeyID());
    }

    public String armoredPublicKey() {
        return armor(publicRing::encode);
    }

    public String armoredSecretKey() {
        return armor(secretRing::encode);
    }

    /** A binary detached signature, as {@code gpg --detach-sign} writes it. */
    public byte[] sign(byte[] data) {
        return sign(data, false);
    }

    /**
     * A binary detached signature whose only issuer is the wildcard key id 0 (no issuer fingerprint), as
     * {@code gpg --throw-keyids} writes it: it names no key, so a verifier has to try each one.
     */
    public byte[] signAnonymously(byte[] data) {
        return sign(data, true);
    }

    private byte[] sign(byte[] data, boolean anonymous) {
        try {
            PGPSecretKey secret = signingSecretKey();
            PGPPrivateKey privateKey = secret.extractPrivateKey(
                    new BcPBESecretKeyDecryptorBuilder(new BcPGPDigestCalculatorProvider()).build(new char[0]));
            PGPSignatureGenerator generator = new PGPSignatureGenerator(
                    new BcPGPContentSignerBuilder(secret.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256),
                    secret.getPublicKey());
            generator.init(PGPSignature.BINARY_DOCUMENT, privateKey);
            if (anonymous) {
                PGPSignatureSubpacketGenerator unhashed = new PGPSignatureSubpacketGenerator();
                unhashed.setIssuerKeyID(false, 0L);
                generator.setHashedSubpackets(new PGPSignatureSubpacketGenerator().generate());
                generator.setUnhashedSubpackets(unhashed.generate());
            }
            generator.update(data);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            generator.generate().encode(out);
            return out.toByteArray();
        } catch (PGPException | IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An ASCII-armored detached signature, as {@code gpg --armor --detach-sign} writes it. */
    public byte[] signArmored(byte[] data) {
        byte[] binary = sign(data);
        return armor(out -> out.write(binary)).getBytes(StandardCharsets.US_ASCII);
    }

    private PGPSecretKey signingSecretKey() {
        PGPSecretKey last = null;
        for (Iterator<PGPSecretKey> keys = secretRing.getSecretKeys(); keys.hasNext(); ) {
            last = keys.next();
        }
        return last;
    }

    private interface Encoder {
        void encode(OutputStream out) throws IOException;
    }

    private static String armor(Encoder encoder) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ArmoredOutputStream armored = new ArmoredOutputStream(bytes)) {
                encoder.encode(armored);
            }
            return bytes.toString(StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The public key with a key revocation signature added, ASCII-armored. */
    public String armoredRevokedPublicKey() {
        try {
            PGPSecretKey primarySecret = secretRing.getSecretKey();
            PGPPrivateKey privateKey = primarySecret.extractPrivateKey(
                    new BcPBESecretKeyDecryptorBuilder(new BcPGPDigestCalculatorProvider()).build(new char[0]));
            PGPPublicKey primary = publicRing.getPublicKey();
            PGPSignatureGenerator generator = new PGPSignatureGenerator(
                    new BcPGPContentSignerBuilder(primary.getAlgorithm(), HashAlgorithmTags.SHA256), primary);
            generator.init(PGPSignature.KEY_REVOCATION, privateKey);
            PGPPublicKey revoked = PGPPublicKey.addCertification(primary, generator.generateCertification(primary));
            PGPPublicKeyRing ring = PGPPublicKeyRing.insertPublicKey(publicRing, revoked);
            return armor(ring::encode);
        } catch (PGPException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Public key of the signing key, for assertions. */
    public PGPPublicKey signingPublicKey() {
        return signingSecretKey().getPublicKey();
    }
}
