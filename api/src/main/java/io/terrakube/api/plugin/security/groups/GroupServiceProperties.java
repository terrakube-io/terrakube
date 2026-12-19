package io.terrakube.api.plugin.security.groups;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.api.groups")
public class GroupServiceProperties {
    private GroupType type;
}

enum GroupType {
    DEX
}
