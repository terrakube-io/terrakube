package io.terrakube.api.plugin.scheduler.module;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.api.module.cache")
public class CacheConfigurationProperties {

    private String maxTotal;
    private String maxIdle;
    private String minIdle;
    private String timeout;
    private String schedule;
}
