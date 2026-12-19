package io.terrakube.api.plugin.cost;

import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/cost/v1/organization/{organizationId}/cost-summary")
public class WorkspaceCostRollupController {

    private final WorkspaceCostRollupService rollupService;

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<WorkspaceCostRollupResponse> getCostSummary(
            @PathVariable("organizationId") String organizationId,
            @RequestParam(name = "projectId", required = false) String projectId,
            Authentication authentication) {
        return ResponseEntity.ok(rollupService.getCostSummary(organizationId, projectId, authentication));
    }
}
