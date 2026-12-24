package io.terrakube.executor.plugin.tfstate.azure;


import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.executor.plugin.tfstate.azure")
public class AzureTerraformStateProperties {

    private String resourceGroupName;
    private String storageAccountName;
    private String storageContainerName;
    private String storageAccessKey;
}
