package io.terrakube.api.rs.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class ResourceNameValidatorTest {

    @ParameterizedTest
    @ValueSource(strings = {"prod", "prod-eu_1", "A", "123_abc-XYZ"})
    void validWorkspaceAndOrganizationNamesPass(String name) {
        assertThat(ResourceNameValidator.validateWorkspaceName(name)).isEmpty();
        assertThat(ResourceNameValidator.validateOrganizationName(name)).isEmpty();
    }

    @Test
    void workspaceAndOrganizationMaxLengthBoundaries() {
        assertThat(ResourceNameValidator.validateOrganizationName("a".repeat(32))).isEmpty();
        assertThat(ResourceNameValidator.validateOrganizationName("a".repeat(33)))
                .contains("Organization name must be 32 characters or fewer");

        assertThat(ResourceNameValidator.validateWorkspaceName("a".repeat(128))).isEmpty();
        assertThat(ResourceNameValidator.validateWorkspaceName("a".repeat(129)))
                .contains("Workspace name must be 128 characters or fewer");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t"})
    void blankNamesAreRejected(String name) {
        assertThat(ResourceNameValidator.validateWorkspaceName(name)).contains("Workspace name is required");
        assertThat(ResourceNameValidator.validateOrganizationName(name)).contains("Organization name is required");
        assertThat(ResourceNameValidator.validateProjectName(name)).contains("Project name is required");
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod:apply", "prod#eu", "prod/eu", "prod.eu", "prod eu", " prod", "prod "})
    void disallowedCharactersInWorkspaceAndOrganizationAreRejected(String name) {
        assertThat(ResourceNameValidator.validateWorkspaceName(name))
                .contains("Workspace name may only contain letters, numbers, hyphens, and underscores");
        assertThat(ResourceNameValidator.validateOrganizationName(name))
                .contains("Organization name may only contain letters, numbers, hyphens, and underscores");
    }

    @ParameterizedTest
    @ValueSource(strings = {"core", "Default Project", "team-alpha_1", "a", "Platform Core 2"})
    void validProjectNamesIncludingSpacesPass(String name) {
        assertThat(ResourceNameValidator.validateProjectName(name)).isEmpty();
    }

    @Test
    void projectMaxLengthBoundaries() {
        assertThat(ResourceNameValidator.validateProjectName("a".repeat(256))).isEmpty();
        assertThat(ResourceNameValidator.validateProjectName("a".repeat(257)))
                .contains("Project name must be 256 characters or fewer");
    }

    @ParameterizedTest
    @ValueSource(strings = {"core:prod", "core#prod", "core/prod", "core.prod", " Default", "Default "})
    void disallowedProjectNamesAreRejected(String name) {
        assertThat(ResourceNameValidator.validateProjectName(name))
                .contains("Project name may only contain letters, numbers, spaces, hyphens, and underscores, and must not start or end with a space");
    }
}
