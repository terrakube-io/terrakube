package io.terrakube.executor.configuration.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class BootstrapConfigurationGuardTest {
    @Test void rejectsCredentialsBeforeProcessing(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        var guard = new BootstrapConfigurationGuard();
        var env = new MockEnvironment().withProperty("TerraformStateType", "ApiTerraformStateImpl");
        assertThrows(IllegalStateException.class, () -> guard.postProcessEnvironment(env, null));
        env.withProperty("ExecutorBootstrapAuthEnabled", "true").withProperty("ExecutorRedisEnabled", "false")
                .withProperty("LogViaApi", "true").withProperty("TerraformStateHttpBackend", "true");
        guard.postProcessEnvironment(env, null);
        var file = java.nio.file.Files.writeString(temp.resolve("secret"), "dummy");
        for (String key : java.util.List.of("InternalSecret", "ExecutorSecretsFile", "TerrakubeRedisPassword",
                InternalSecretLoader.PROP_AWS_ACCESS_KEY, "GcpTerraformOutputCredentials")) {
            env.setProperty(key, file.toString());
            assertThrows(IllegalStateException.class, () -> guard.postProcessEnvironment(env, null));
            env.setProperty(key, "");
        }
        assertEquals("dummy", java.nio.file.Files.readString(file));
        env.setProperty("LogViaApi", "false");
        assertThrows(IllegalStateException.class, () -> guard.postProcessEnvironment(env, null));
    }
}
