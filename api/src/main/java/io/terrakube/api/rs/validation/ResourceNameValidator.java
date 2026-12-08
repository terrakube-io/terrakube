package io.terrakube.api.rs.validation;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Validates resource names across Elide and TFE-compatible endpoints, enforcing allowed characters
 * and the maximum column lengths defined in Liquibase migrations.
 */
public final class ResourceNameValidator {

    public static final int ORGANIZATION_NAME_MAX_LENGTH = 32;
    public static final int WORKSPACE_NAME_MAX_LENGTH = 128;
    public static final int PROJECT_NAME_MAX_LENGTH = 256;

    private static final Pattern SLUG_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+$");
    private static final Pattern PROJECT_PATTERN = Pattern.compile("^[A-Za-z0-9_-](?:[A-Za-z0-9 _-]*[A-Za-z0-9_-])?$");

    private ResourceNameValidator() {}

    public static Optional<String> validateWorkspaceName(String name) {
        return validateSlug("Workspace", name, WORKSPACE_NAME_MAX_LENGTH);
    }

    public static Optional<String> validateOrganizationName(String name) {
        return validateSlug("Organization", name, ORGANIZATION_NAME_MAX_LENGTH);
    }

    public static Optional<String> validateProjectName(String name) {
        Optional<String> basicError = validateRequiredAndLength("Project", name, PROJECT_NAME_MAX_LENGTH);
        if (basicError.isPresent()) {
            return basicError;
        }
        if (!PROJECT_PATTERN.matcher(name).matches()) {
            return Optional.of(
                    "Project name may only contain letters, numbers, spaces, hyphens, and underscores, and must not start or end with a space");
        }
        return Optional.empty();
    }

    private static Optional<String> validateSlug(String resourceLabel, String name, int maxLength) {
        Optional<String> basicError = validateRequiredAndLength(resourceLabel, name, maxLength);
        if (basicError.isPresent()) {
            return basicError;
        }
        if (!SLUG_PATTERN.matcher(name).matches()) {
            return Optional.of(
                    resourceLabel + " name may only contain letters, numbers, hyphens, and underscores");
        }
        return Optional.empty();
    }

    private static Optional<String> validateRequiredAndLength(String resourceLabel, String name, int maxLength) {
        if (name == null || name.isBlank()) {
            return Optional.of(resourceLabel + " name is required");
        }
        if (name.length() > maxLength) {
            return Optional.of(resourceLabel + " name must be " + maxLength + " characters or fewer");
        }
        return Optional.empty();
    }
}
