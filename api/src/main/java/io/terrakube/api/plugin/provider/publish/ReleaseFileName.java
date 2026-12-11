package io.terrakube.api.plugin.provider.publish;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A file of a provider release, named the way provider release tooling (GoReleaser with the provider template)
 * names it. The name decides what the file is; nothing the client says about it is trusted:
 * <ul>
 *   <li>{@code terraform-provider-{name}_{version}_SHA256SUMS}: the checksums file</li>
 *   <li>{@code terraform-provider-{name}_{version}_SHA256SUMS.sig}: its binary detached signature</li>
 *   <li>{@code terraform-provider-{name}_{version}_manifest.json}: the protocol versions</li>
 *   <li>{@code terraform-provider-{name}_{version}_{os}_{arch}.zip}: a platform package</li>
 * </ul>
 * Provider names have no underscore and versions have none either, so the name splits without ambiguity.
 */
public record ReleaseFileName(Role role, String fileName, String os, String arch) {

    public enum Role {
        CHECKSUMS, SIGNATURE, MANIFEST, PACKAGE
    }

    /**
     * Go operating systems and architectures a provider binary can be built for (research D15). Wider than the
     * platforms Terraform and OpenTofu are released for, on purpose: a publisher may build for a platform the
     * CLIs add later.
     */
    public static final Set<String> OPERATING_SYSTEMS = Set.of(
            "aix", "darwin", "dragonfly", "freebsd", "illumos", "linux", "netbsd", "openbsd", "solaris", "windows");
    public static final Set<String> ARCHITECTURES = Set.of(
            "386", "amd64", "arm", "arm64", "loong64", "mips", "mips64", "mips64le", "mipsle", "ppc64", "ppc64le",
            "riscv64", "s390x");

    public static final int MAX_VERSION_LENGTH = 64;

    // The shape of a version. The dot-separated identifiers after '-' and '+' are checked by validIdentifiers, which
    // keeps the expression simple. Repetitions are possessive: what follows them is a character they never match.
    private static final Pattern SEMVER = Pattern.compile(
            "(?:0|[1-9]\\d*+)\\.(?:0|[1-9]\\d*+)\\.(?:0|[1-9]\\d*+)(?:-([0-9a-zA-Z.-]++))?(?:\\+([0-9a-zA-Z.-]++))?");
    // A numeric identifier with a leading zero, which a pre-release must not have (semver 2.0.0, item 9).
    private static final Pattern LEADING_ZERO = Pattern.compile("0\\d++");
    private static final Pattern PLATFORM = Pattern.compile("([a-z0-9]+)_([a-z0-9]+)\\.zip");

    public static boolean isValidVersion(String version) {
        if (version == null || version.length() > MAX_VERSION_LENGTH) {
            return false;
        }
        Matcher matcher = SEMVER.matcher(version);
        return matcher.matches() && validIdentifiers(matcher.group(1), true) && validIdentifiers(matcher.group(2), false);
    }

    /** No identifier is empty, and a numeric pre-release identifier has no leading zero (semver 2.0.0, items 9, 10). */
    private static boolean validIdentifiers(String identifiers, boolean preRelease) {
        if (identifiers == null) {
            return true;
        }
        for (String identifier : identifiers.split("\\.", -1)) {
            if (identifier.isEmpty() || (preRelease && LEADING_ZERO.matcher(identifier).matches())) {
                return false;
            }
        }
        return true;
    }

    public static String prefix(String provider, String version) {
        return "terraform-provider-" + provider + "_" + version + "_";
    }

    public static String checksumsName(String provider, String version) {
        return prefix(provider, version) + "SHA256SUMS";
    }

    public static String signatureName(String provider, String version) {
        return checksumsName(provider, version) + ".sig";
    }

    public static String manifestName(String provider, String version) {
        return prefix(provider, version) + "manifest.json";
    }

    public static String packageName(String provider, String version, String os, String arch) {
        return prefix(provider, version) + os + "_" + arch + ".zip";
    }

    /**
     * Reads {@code fileName} as a file of {@code provider} {@code version}, both already validated.
     *
     * @throws ProviderPublishException 400 {@code unexpected_file_name} or {@code unknown_platform}
     */
    public static ReleaseFileName parse(String provider, String version, String fileName) {
        String prefix = prefix(provider, version);
        if (fileName == null || !fileName.startsWith(prefix)) {
            throw unexpected(provider, version, fileName);
        }
        String rest = fileName.substring(prefix.length());
        switch (rest) {
            case "SHA256SUMS" -> {
                return new ReleaseFileName(Role.CHECKSUMS, fileName, null, null);
            }
            case "SHA256SUMS.sig" -> {
                return new ReleaseFileName(Role.SIGNATURE, fileName, null, null);
            }
            case "manifest.json" -> {
                return new ReleaseFileName(Role.MANIFEST, fileName, null, null);
            }
            default -> {
                var platform = PLATFORM.matcher(rest);
                if (!platform.matches()) {
                    throw unexpected(provider, version, fileName);
                }
                String os = platform.group(1);
                String arch = platform.group(2);
                if (!OPERATING_SYSTEMS.contains(os) || !ARCHITECTURES.contains(arch)) {
                    throw ProviderPublishException.badRequest("unknown_platform",
                            fileName + ": " + os + "_" + arch + " is not a known platform. Known operating systems: "
                                    + String.join(", ", OPERATING_SYSTEMS.stream().sorted().toList())
                                    + "; architectures: " + String.join(", ", ARCHITECTURES.stream().sorted().toList()) + ".",
                            fileName);
                }
                return new ReleaseFileName(Role.PACKAGE, fileName, os, arch);
            }
        }
    }

    private static ProviderPublishException unexpected(String provider, String version, String fileName) {
        String prefix = prefix(provider, version);
        return ProviderPublishException.badRequest("unexpected_file_name",
                fileName + " is not a file of " + provider + " " + version + ". Expected " + prefix + "SHA256SUMS, "
                        + prefix + "SHA256SUMS.sig, " + prefix + "manifest.json or " + prefix + "{os}_{arch}.zip.",
                fileName);
    }
}
