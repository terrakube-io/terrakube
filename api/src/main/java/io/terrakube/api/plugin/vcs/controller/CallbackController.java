package io.terrakube.api.plugin.vcs.controller;

import lombok.extern.slf4j.Slf4j;
import io.terrakube.api.plugin.vcs.TokenService;
import io.terrakube.api.plugin.vcs.VcsOAuthStateService;
import io.terrakube.api.plugin.vcs.VcsUrlPolicy;
import io.terrakube.api.rs.vcs.Vcs;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

@Slf4j
@RestController
@RequestMapping("/callback/v1")
public class CallbackController {

    private static final String CONNECT_AGAIN = " Connect again from the VCS settings.";

    @Autowired
    TokenService tokenService;

    @Autowired
    VcsOAuthStateService vcsOAuthStateService;

    @Autowired
    VcsUrlPolicy urlPolicy;

    // Public: the VCS provider redirects the browser here. The code is accepted only with the one-time state that a
    // user who may manage this connection got from /vcs/v1/{vcsId}/oauth-state (GHSA-3gxq-4hpv-r8g2). Without it the
    // connection is left as it is, so a flow someone else started with their own VCS account cannot replace its token.
    @GetMapping("/vcs/{vcsId}")
    public ResponseEntity<String> connected(@PathVariable("vcsId") String vcsId,
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String state) {
        if (code == null || code.isBlank()) {
            if (state == null || state.isBlank()) {
                return ResponseEntity.ok().build();
            }
            // The user declined at the provider (error=access_denied) or it sent no code. The state is used up so
            // the link cannot be completed later, and nothing else changes.
            vcsOAuthStateService.decline(vcsId, state);
            return text(HttpStatus.BAD_REQUEST,
                    "The VCS provider returned no authorization code, so the connection was not changed." + CONNECT_AGAIN);
        }
        // An unknown connection gets the same answer as a bad state, so the callback is not an existence oracle.
        Vcs vcs = vcsOAuthStateService.consume(vcsId, state);
        if (vcs == null) {
            log.warn("Rejected OAuth callback for {}: unknown connection, or missing, used or expired state", vcsId);
            return text(HttpStatus.FORBIDDEN,
                    "This connection was not started from Terrakube, or the link expired." + CONNECT_AGAIN);
        }
        // A state issued by an older API must not authorize a request to an unsafe legacy endpoint.
        if (urlPolicy.validationError(vcs).isPresent()) {
            return text(HttpStatus.BAD_REQUEST, "Correct the VCS URLs in Terrakube before connecting.");
        }
        log.info("Updating connection for vcs {}", vcs.getId());
        TokenService.ConnectResult result;
        try {
            result = tokenService.generateAccessToken(vcs, code);
        } catch (RuntimeException e) {
            // Rolled back, for example when the token refresh could not be scheduled.
            log.error("Connecting VCS {} failed: {}", vcs.getId(), e.getClass().getSimpleName());
            result = new TokenService.ConnectResult(false, "");
        }
        if (!result.connected()) {
            return text(HttpStatus.BAD_GATEWAY, "Terrakube could not finish connecting to the VCS provider." + CONNECT_AGAIN);
        }

        if (result.redirectUrl() != null && !result.redirectUrl().isBlank()
                && urlPolicy.isValidRedirect(result.redirectUrl())) {
            HttpHeaders headers = new HttpHeaders();
            headers.add("location", result.redirectUrl());
            return new ResponseEntity<String>(headers, HttpStatus.FOUND);
        }
        return text(HttpStatus.OK, "Connected");
    }

    private static ResponseEntity<String> text(HttpStatus status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.TEXT_PLAIN).body(body);
    }
}
