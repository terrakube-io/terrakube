package io.terrakube.api;

import io.terrakube.api.plugin.token.login.DexExchangeClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Shared configuration for the Terraform login broker tests. Keeping the properties and the
 * DexExchangeClient mock in one place lets those test classes share one cached Spring context.
 */
@TestPropertySource(properties = {
    "io.terrakube.token.login.enabled=true",
    "io.terrakube.token.login.api-url=http://127.0.0.1:18080",
    "io.terrakube.token.login.max-days=90"
})
abstract class LoginBrokerEnabledTestBase extends ServerApplicationTests {

    @MockitoBean
    protected DexExchangeClient dexExchangeClient;
}
