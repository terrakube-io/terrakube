package io.terrakube.executor.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.PropertySource;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Resolves the modules of public registry hosts through the registry's module pull-through. See
 * docs/ops/registry-module-mirror.md.
 */
@Component
@Getter
@Setter
@PropertySource(value = "classpath:application.properties", ignoreResourceNotFound = true)
@PropertySource(value = "classpath:application-${spring.profiles.active}.properties", ignoreResourceNotFound = true)
@ConfigurationProperties(prefix = "io.terrakube.module-mirror")
public class ModuleMirrorProperties {

    // Write a host block per registry host below into the job's CLI configuration.
    private boolean enabled = false;
    // Registry hosts whose modules.v1 service is pointed at the registry. They must be upstreams of the registry.
    private List<String> hosts = new ArrayList<>(List.of("registry.terraform.io", "registry.opentofu.org"));
}
