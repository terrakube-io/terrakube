package io.terrakube.api.plugin.provider.publish;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A provider release as GoReleaser builds it, in memory: one zip per platform holding
 * {@code terraform-provider-{name}_v{version}}, a manifest, the SHA256SUMS over all of them, and a binary signature.
 */
public final class TestRelease {

    public final String provider;
    public final String version;
    public final Map<String, byte[]> files = new LinkedHashMap<>();

    public TestRelease(String provider, String version, PgpTestKeys signer, String... platforms) {
        this.provider = provider;
        this.version = version;
        for (String platform : platforms) {
            files.put(packageName(platform), zip("terraform-provider-" + provider + "_v" + version, platform));
        }
        files.put(manifestName(), "{\"version\":1,\"metadata\":{\"protocol_versions\":[\"6.0\"]}}"
                .getBytes(StandardCharsets.UTF_8));
        StringBuilder sums = new StringBuilder();
        files.forEach((name, content) -> sums.append(sha256(content)).append("  ").append(name).append('\n'));
        byte[] checksums = sums.toString().getBytes(StandardCharsets.US_ASCII);
        files.put(checksumsName(), checksums);
        files.put(signatureName(), signer.sign(checksums));
    }

    public String packageName(String platform) {
        return "terraform-provider-" + provider + "_" + version + "_" + platform + ".zip";
    }

    public String checksumsName() {
        return "terraform-provider-" + provider + "_" + version + "_SHA256SUMS";
    }

    public String signatureName() {
        return checksumsName() + ".sig";
    }

    public String manifestName() {
        return "terraform-provider-" + provider + "_" + version + "_manifest.json";
    }

    public byte[] file(String name) {
        return files.get(name);
    }

    public static byte[] zip(String entryName, String content) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry(entryName));
                zip.write(("#!/bin/sh\necho " + content + "\n").getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
