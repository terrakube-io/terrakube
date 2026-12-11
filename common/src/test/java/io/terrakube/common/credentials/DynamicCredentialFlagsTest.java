package io.terrakube.common.credentials;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamicCredentialFlagsTest {
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", " TRUE ", "1", "", " ", "yes", "0", "typo"})
    void aPresentFlagPreservesLegacyOptIn(String value) {
        var environment = new HashMap<String, String>();
        environment.put("flag", value);
        assertTrue(DynamicCredentialFlags.isEnabled(environment, "flag"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", " FALSE ", "False"})
    void explicitFalseDisablesCredentials(String value) {
        assertFalse(DynamicCredentialFlags.isEnabled(Map.of("flag", value), "flag"));
    }

    @Test
    void absentFlagDoesNotEnableCredentials() {
        assertFalse(DynamicCredentialFlags.isEnabled(Map.of(), "flag"));
    }
}
