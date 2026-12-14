package io.terrakube.executor.plugin.tfstate.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.PropertySource;
import org.springframework.stereotype.Component;

@Component
@Getter
@Setter
@PropertySource(value = "classpath:application.properties", ignoreResourceNotFound = true)
@PropertySource(value = "classpath:application-${spring.profiles.active}.properties", ignoreResourceNotFound = true)
@ConfigurationProperties(prefix = "io.terrakube.executor.plugin.tfstate")
public class TerraformStateProperties {

    private TerraformStateType type;
    private boolean httpBackend;
    private int httpTokenTtlMinutes = 360;
    /** ApiTerraformStateImpl: how long to wait for a connection to the API. */
    private int apiConnectTimeoutSeconds = 10;
    /** ApiTerraformStateImpl: how long one request may take until the API answers, the upload included. */
    private int apiRequestTimeoutSeconds = 600;
}

