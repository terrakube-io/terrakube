package io.terrakube.api.plugin.storage.gcp;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.storage.gcp")
public class GcpStorageTypeProperties {

    private String credentials;

    private String bucketName;

    private String projectId;
}
