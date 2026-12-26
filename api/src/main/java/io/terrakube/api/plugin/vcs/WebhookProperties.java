package io.terrakube.api.plugin.vcs;

import jakarta.annotation.PostConstruct;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/**
 * Configuration properties for VCS webhooks.
 */
@Component
@Slf4j
@Validated
@Getter
@Setter
@ConfigurationProperties(prefix = "io.terrakube.webhook")
public class WebhookProperties {

    /**
     * Whether to filter pull request webhooks and PR comments by target (base) branch.
     * When true, workspace qualification verifies that the PR's target (base) branch matches the workspace's configured branch.
     * Trigger branch patterns continue to match against the PR source (head) branch.
     * Defaults to false for backward compatibility.
     */
    private boolean prBaseBranchFilter = false;

    /** GitHub verifies TLS unless an operator explicitly opts out for a private certificate. */
    @Pattern(regexp = "0|1", message = "must be 0 or 1")
    private String insecureSsl = "0";

    @PostConstruct
    public void checkSettings() {
        if ("1".equals(insecureSsl)) {
            log.warn("io.terrakube.webhook.insecure-ssl=1 disables TLS certificate verification for GitHub "
                    + "webhooks. Use 0 (the default) unless GitHub cannot verify the endpoint certificate.");
        }
    }
}
