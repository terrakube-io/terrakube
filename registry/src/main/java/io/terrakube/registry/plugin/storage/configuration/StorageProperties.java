package io.terrakube.registry.plugin.storage.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.registry.plugin.storage")
public class StorageProperties {
    private StorageType type;
}

enum StorageType {
    Local,
    AzureStorageImpl,
    AwsStorageImpl,
    GcpStorageImpl
}
