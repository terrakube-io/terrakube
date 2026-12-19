package io.terrakube.api.plugin.storage.azure;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.storage.azure")
public class AzureStorageTypeProperties {

    private String accountName;
    private String accountKey;
}
