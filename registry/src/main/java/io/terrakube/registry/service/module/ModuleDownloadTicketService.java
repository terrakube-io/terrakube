package io.terrakube.registry.service.module;

import io.jsonwebtoken.io.Decoders;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Address;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

@Slf4j
@Service
public class ModuleDownloadTicketService {

    private static final Pattern BOUND = Pattern.compile("([0-9a-f]{64})\\.([0-9]{1,19}\\.[0-9a-f]{64})");

    private final String internalSecret;
    private final int ticketTtlSeconds;

    public ModuleDownloadTicketService(
            @Value("${io.terrakube.token.internal:}") String internalSecret,
            @Value("${io.terrakube.registry.ticket-ttl-seconds:300}") int ticketTtlSeconds) {
        if (internalSecret == null || internalSecret.isBlank()) {
            throw new IllegalArgumentException("Missing required configuration property: io.terrakube.token.internal");
        }
        this.internalSecret = internalSecret;
        this.ticketTtlSeconds = ticketTtlSeconds;
    }

    public String generateTicket(String organization, String module, String provider, String version) {
        return generate(String.join("/", organization, module, provider, version));
    }

    public boolean validateTicket(String ticket, String organization, String module, String provider, String version) {
        return validate(ticket, String.join("/", organization, module, provider, version));
    }

    /**
     * A separate, short-lived ticket binds a shared download to the live grant and release. The
     * opaque binding contains no token or tenant identifier. Check the signature before any API call.
     */
    String generateBoundTicket(String purpose, Address address, String version, String binding) {
        String path = String.join("/", purpose, address.organization(), address.module(), address.provider(), version, binding);
        return purpose + "." + binding + "." + generate(path, Math.min(60, ticketTtlSeconds));
    }

    Optional<String> binding(String purpose, String ticket, Address address, String version) {
        if (ticket == null || !ticket.startsWith(purpose + ".")) {
            return Optional.empty();
        }
        var match = BOUND.matcher(ticket.substring(purpose.length() + 1));
        if (!match.matches()) {
            return Optional.empty();
        }
        String binding = match.group(1);
        String path = String.join("/", purpose, address.organization(), address.module(), address.provider(), version, binding);
        return validate(match.group(2), path) ? Optional.of(binding) : Optional.empty();
    }

    /**
     * Ticket for one provider mirror archive. The signed string starts with {@code mirror/} and has eight
     * parts against five for a module, and no part can contain a slash, so a module ticket never validates
     * as a mirror ticket or the other way round.
     */
    public String generateMirrorTicket(String organization, String hostname, String namespace, String type,
            String version, String platform) {
        return generate(mirrorPath(organization, hostname, namespace, type, version, platform));
    }

    public boolean validateMirrorTicket(String ticket, String organization, String hostname, String namespace,
            String type, String version, String platform) {
        return validate(ticket, mirrorPath(organization, hostname, namespace, type, version, platform));
    }

    /**
     * Ticket for one stored release file of a hosted provider. The signed string starts with
     * {@code provider-file/} and has five parts plus the expiry, so it never validates as a module or mirror ticket.
     */
    public String createProviderFileTicket(String organizationId, String providerId, String versionId, String filename) {
        return generate(providerFilePath(organizationId, providerId, versionId, filename));
    }

    public boolean validateProviderFileTicket(String ticket, String organizationId, String providerId, String versionId,
            String filename) {
        return validate(ticket, providerFilePath(organizationId, providerId, versionId, filename));
    }

    private static String providerFilePath(String organizationId, String providerId, String versionId, String filename) {
        return String.join("/", "provider-file", organizationId, providerId, versionId, filename);
    }

    private static String mirrorPath(String organization, String hostname, String namespace, String type,
            String version, String platform) {
        return String.join("/", "mirror", organization, hostname, namespace, type, version, platform);
    }

    private String generate(String path) {
        return generate(path, ticketTtlSeconds);
    }

    private String generate(String path, int ttl) {
        long expTimestamp = Instant.now().getEpochSecond() + ttl;
        byte[] signature = sign(path + "/" + expTimestamp);
        return expTimestamp + "." + HexFormat.of().formatHex(signature);
    }

    private boolean validate(String ticket, String path) {
        if (ticket == null || ticket.isBlank()) {
            return false;
        }

        int dotIdx = ticket.indexOf('.');
        if (dotIdx <= 0 || dotIdx == ticket.length() - 1) {
            log.warn("Malformed download ticket: missing delimiter or signature");
            return false;
        }

        long expTimestamp;
        try {
            expTimestamp = Long.parseLong(ticket.substring(0, dotIdx));
        } catch (NumberFormatException e) {
            log.warn("Malformed download ticket expiration timestamp: {}", ticket.substring(0, dotIdx));
            return false;
        }

        if (Instant.now().getEpochSecond() > expTimestamp) {
            log.warn("Expired download ticket for {} (exp: {})", path, expTimestamp);
            return false;
        }

        byte[] actualSig;
        try {
            actualSig = HexFormat.of().parseHex(ticket.substring(dotIdx + 1));
        } catch (Exception e) {
            log.warn("Malformed download ticket signature hex");
            return false;
        }

        byte[] expectedSig = sign(path + "/" + expTimestamp);

        boolean matches = MessageDigest.isEqual(expectedSig, actualSig);
        if (!matches) {
            log.warn("Invalid signature on download ticket for {}", path);
        }
        return matches;
    }

    private byte[] sign(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            byte[] keyBytes = getSecretBytes();
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to calculate HMAC-SHA256 signature for module download ticket", e);
        }
    }

    private byte[] getSecretBytes() {
        try {
            return Decoders.BASE64URL.decode(internalSecret);
        } catch (Exception e) {
            return internalSecret.getBytes(StandardCharsets.UTF_8);
        }
    }
}
