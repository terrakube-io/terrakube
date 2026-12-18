package io.terrakube.api.plugin.json;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.terraform.json")
public class TerraformJsonProperties {
    private String releasesUrl;
    private Long cacheExpirationMinutes = 30L;
}
