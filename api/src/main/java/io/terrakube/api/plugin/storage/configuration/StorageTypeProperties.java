package io.terrakube.api.plugin.storage.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.storage")
public class StorageTypeProperties {
    private StorageTypeEnum type;
}

enum StorageTypeEnum {
    AWS,
    AZURE,
    GCP,
    LOCAL
}
