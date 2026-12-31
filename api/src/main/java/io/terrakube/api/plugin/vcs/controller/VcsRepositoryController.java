package io.terrakube.api.plugin.vcs.controller;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.terrakube.api.plugin.vcs.VcsOAuthStateService;
import io.terrakube.api.plugin.vcs.VcsUrlPolicy;
import io.terrakube.api.plugin.vcs.discovery.VcsGroupSummary;
import io.terrakube.api.plugin.vcs.discovery.VcsRepositoryDiscoveryFacade;
import io.terrakube.api.plugin.vcs.discovery.VcsRepositoryPage;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequestMapping("/vcs/v1")
public class VcsRepositoryController {

    private final VcsRepositoryDiscoveryFacade discoveryFacade;
    private final VcsRepository vcsRepository;
    private final VcsOAuthStateService vcsOAuthStateService;
    private final VcsUrlPolicy urlPolicy;

    public VcsRepositoryController(VcsRepositoryDiscoveryFacade discoveryFacade, VcsRepository vcsRepository,
            VcsOAuthStateService vcsOAuthStateService, VcsUrlPolicy urlPolicy) {
        this.discoveryFacade = discoveryFacade;
        this.vcsRepository = vcsRepository;
        this.vcsOAuthStateService = vcsOAuthStateService;
        this.urlPolicy = urlPolicy;
    }

    /** A one-time OAuth state to send to the VCS provider when connecting this VCS; see VcsOAuthStateService. */
    @PostMapping("/{vcsId}/oauth-state")
    @PreAuthorize("@vcsRepositoryAccessService.hasManagePermission(authentication, #vcsId)")
    public ResponseEntity<Map<String, String>> oauthState(@PathVariable String vcsId) {
        Vcs vcs = vcsRepository.findById(UUID.fromString(vcsId)).orElse(null);
        if (vcs == null) {
            return ResponseEntity.notFound().build();
        }
        if (!VcsOAuthStateService.usesOAuth(vcs)) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "This VCS connection does not use OAuth, so it cannot be connected this way."));
        }
        var error = urlPolicy.validationError(vcs);
        if (error.isPresent()) {
            return ResponseEntity.badRequest().body(Map.of("error", error.get()));
        }
        String state = vcsOAuthStateService.issue(vcs.getId());
        if (state == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("state", state));
    }

    @GetMapping("/{vcsId}/groups")
    @PreAuthorize("@vcsRepositoryAccessService.hasViewPermission(authentication, #vcsId)")
    public ResponseEntity<List<VcsGroupSummary>> listGroups(@PathVariable String vcsId) {
        Vcs vcs = vcsRepository.findById(UUID.fromString(vcsId)).orElse(null);
        if (vcs == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(discoveryFacade.listGroups(vcs));
    }

    @GetMapping("/{vcsId}/repositories")
    @PreAuthorize("@vcsRepositoryAccessService.hasViewPermission(authentication, #vcsId)")
    public ResponseEntity<VcsRepositoryPage> listRepositories(@PathVariable String vcsId,
            @RequestParam String group,
            @RequestParam(required = false, defaultValue = "") String search,
            @RequestParam(required = false, defaultValue = "1") int page) {
        Vcs vcs = vcsRepository.findById(UUID.fromString(vcsId)).orElse(null);
        if (vcs == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(discoveryFacade.listRepositories(vcs, group, search, page));
    }
}
