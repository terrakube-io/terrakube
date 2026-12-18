package io.terrakube.executor.plugin.tfstate.gcp;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.executor.plugin.tfstate.gcp")
public class GcpTerraformStateProperties {

    private String credentials;

    private String bucketName;

    private String projectId;
}
