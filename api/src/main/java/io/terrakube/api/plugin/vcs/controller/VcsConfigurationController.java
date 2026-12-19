package io.terrakube.api.plugin.vcs.controller;

import java.util.Map;

import io.terrakube.api.plugin.routing.PublicUrls;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class VcsConfigurationController {

    private final PublicUrls publicUrls;

    public VcsConfigurationController(PublicUrls publicUrls) {
        this.publicUrls = publicUrls;
    }

    /** Share the resolved OAuth callback URL with the UI. */
    @GetMapping("/vcs/v1/config")
    @PreAuthorize("@vcsConfigurationAccessService.isExternalUser(authentication)")
    public ResponseEntity<Map<String, String>> configuration() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("oauthBaseUrl", publicUrls.oauthBaseUrl()));
    }
}
