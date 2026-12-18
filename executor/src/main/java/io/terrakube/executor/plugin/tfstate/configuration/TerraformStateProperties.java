package io.terrakube.executor.plugin.tfstate.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.executor.plugin.tfstate")
public class TerraformStateProperties {

    private TerraformStateType type;
    private boolean httpBackend;
    private int httpTokenTtlMinutes = 360;
}

