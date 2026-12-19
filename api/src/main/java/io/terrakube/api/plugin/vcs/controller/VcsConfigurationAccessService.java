package io.terrakube.api.plugin.vcs.controller;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;

import io.terrakube.api.plugin.security.token.InternalTokenClassifier;
import io.terrakube.api.plugin.security.token.InternalTokenType;

/** Access control for VCS configuration used by interactive browser clients. */
@Service
public class VcsConfigurationAccessService {

    public boolean isExternalUser(Authentication authentication) {
        return authentication instanceof JwtAuthenticationToken jwt
                && InternalTokenClassifier.classify(jwt.getTokenAttributes()) == InternalTokenType.NOT_INTERNAL;
    }
}
