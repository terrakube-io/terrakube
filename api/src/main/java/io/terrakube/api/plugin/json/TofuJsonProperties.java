package io.terrakube.api.plugin.json;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.tofu.json")
public class TofuJsonProperties {
    private String releasesUrl;
    private Long cacheExpirationMinutes;
    private String githubToken;
}
