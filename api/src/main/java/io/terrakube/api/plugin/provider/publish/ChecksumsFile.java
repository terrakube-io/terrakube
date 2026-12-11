package io.terrakube.api.plugin.provider.publish;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A release checksums file as {@code sha256sum} writes it: one {@code <64 hex>  <file name>} line per file. Terraform
 * reads it the same way (split on whitespace, two fields), so a file this class accepts gives the CLIs a hash for
 * every listed package. The signature covers these exact bytes, so they are kept as uploaded.
 */
public final class ChecksumsFile {

    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");

    private final String text;
    private final Map<String, String> entries;

    private ChecksumsFile(String text, Map<String, String> entries) {
        this.text = text;
        this.entries = entries;
    }

    /** @throws ProviderPublishException 422 {@code invalid_checksums_file} */
    public static ChecksumsFile parse(byte[] content, String fileName) {
        String text;
        try {
            text = StandardCharsets.US_ASCII.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            throw invalid(fileName, "it is not plain ASCII text");
        }
        Map<String, String> entries = new LinkedHashMap<>();
        String[] lines = text.split("\n", -1);
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index].strip();
            if (line.isEmpty()) {
                continue;
            }
            String[] fields = line.split("\\s+");
            if (fields.length != 2 || !SHA256.matcher(fields[0]).matches()) {
                throw invalid(fileName, "line " + (index + 1) + " is not \"<sha256>  <file name>\"");
            }
            String name = fields[1].startsWith("*") ? fields[1].substring(1) : fields[1];
            if (name.isEmpty() || entries.putIfAbsent(name, fields[0].toLowerCase(Locale.ROOT)) != null) {
                throw invalid(fileName, "line " + (index + 1) + " lists " + name + " a second time");
            }
        }
        if (entries.isEmpty()) {
            throw invalid(fileName, "it lists no file");
        }
        return new ChecksumsFile(text, Collections.unmodifiableMap(entries));
    }

    /** The lowercase SHA-256 the file lists for {@code fileName}; file names are compared exactly. */
    public Optional<String> sha256For(String fileName) {
        return Optional.ofNullable(entries.get(fileName));
    }

    public Map<String, String> entries() {
        return entries;
    }

    public String text() {
        return text;
    }

    private static ProviderPublishException invalid(String fileName, String why) {
        return ProviderPublishException.unprocessable("invalid_checksums_file",
                fileName + " is not a checksums file: " + why + ". Create it with sha256sum.", fileName);
    }
}
