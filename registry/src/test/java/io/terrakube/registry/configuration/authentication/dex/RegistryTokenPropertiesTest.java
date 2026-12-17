package io.terrakube.registry.configuration.authentication.dex;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryTokenPropertiesTest {

    @Test
    void acceptsBothSecrets() {
        assertThatCode(() -> properties("cGF0", "aW50ZXJuYWw=").requireSecrets()).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "${PatSecret}"})
    void refusesAMissingPatSecret(String pat) {
        assertThatThrownBy(() -> properties(pat, "aW50ZXJuYWw=").requireSecrets())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PatSecret");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "${InternalSecret}"})
    void refusesAMissingInternalSecret(String internal) {
        assertThatThrownBy(() -> properties("cGF0", internal).requireSecrets())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("InternalSecret");
    }

    private static RegistryTokenProperties properties(String pat, String internal) {
        RegistryTokenProperties properties = new RegistryTokenProperties();
        properties.setPat(pat);
        properties.setInternal(internal);
        return properties;
    }
}
