package io.terrakube.api.plugin.token.team;

import io.terrakube.api.plugin.security.rbac.RbacService;
import io.terrakube.api.plugin.security.user.AuthenticatedUser;
import io.terrakube.api.plugin.token.TokenIssuancePolicy;
import io.terrakube.api.repository.TeamRepository;
import io.terrakube.api.rs.team.Team;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TeamTokenControllerTest {

    @Mock
    private RbacService rbacService;

    @Mock
    private TeamTokenService teamTokenService;

    @Mock
    private TeamRepository teamRepository;

    @Mock
    private TokenIssuancePolicy tokenIssuancePolicy;

    @Mock
    private AuthenticatedUser authenticatedUser;

    private TeamTokenController controller;

    @BeforeEach
    void setUp() {
        controller = new TeamTokenController(
                null,
                null,
                rbacService,
                teamTokenService,
                teamRepository,
                "admin",
                tokenIssuancePolicy,
                authenticatedUser);
    }

    private JwtAuthenticationToken createJwtAuth() {
        Jwt jwt = new Jwt("token-value", Instant.now(), Instant.now().plusSeconds(3600),
                Map.of("alg", "none"),
                Map.of("sub", "user@example.com", "email", "user@example.com", "groups", List.of("DEV_TEAM")));
        return new JwtAuthenticationToken(jwt);
    }

    @Test
    void createToken_whenCallerIsNotMemberOfGroup_throwsForbidden403() {
        JwtAuthenticationToken auth = createJwtAuth();
        TeamTokenController.GroupTokenRequest request = new TeamTokenController.GroupTokenRequest();
        request.setGroup("OTHER_TEAM");
        request.setDays(7);

        when(teamTokenService.createTeamToken(eq("OTHER_TEAM"), eq(7), eq(0), eq(0), any(), eq(auth)))
                .thenReturn("");

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                controller.createToken(request, auth));

        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        assertTrue(ex.getReason().contains("OTHER_TEAM"));
    }

    @Test
    void createToken_whenCallerIsMemberOfGroup_returnsCreated201WithToken() {
        JwtAuthenticationToken auth = createJwtAuth();
        TeamTokenController.GroupTokenRequest request = new TeamTokenController.GroupTokenRequest();
        request.setGroup("DEV_TEAM");
        request.setDays(7);

        when(teamTokenService.createTeamToken(eq("DEV_TEAM"), eq(7), eq(0), eq(0), any(), eq(auth)))
                .thenReturn("valid-jwt-token");

        ResponseEntity<TeamTokenController.TeamToken> response = controller.createToken(request, auth);

        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("valid-jwt-token", response.getBody().getToken());
    }

    @Test
    void createToken_whenPrincipalNotJwt_throwsUnauthorized401() {
        TeamTokenController.GroupTokenRequest request = new TeamTokenController.GroupTokenRequest();
        request.setGroup("DEV_TEAM");

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                controller.createToken(request, () -> "non-jwt-principal"));

        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatusCode());
    }

    @Test
    void searchTeams_delegatesSuperUserStatusToAuthenticatedUser() {
        JwtAuthenticationToken auth = createJwtAuth();
        when(teamTokenService.getCurrentGroups(auth)).thenReturn(List.of("DEV_TEAM", "admin"));
        when(authenticatedUser.isSuperUser(any())).thenReturn(true);

        ResponseEntity<?> response = controller.SearchTeams(auth);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().toString().contains("CurrentGroupsResponse")
                || getBooleanField(response.getBody(), "superUser"));
        verify(authenticatedUser).isSuperUser(any());
    }

    @Test
    void searchTeams_whenAuthenticatedUserReturnsFalse_marksNotSuperUser() {
        JwtAuthenticationToken auth = createJwtAuth();
        when(teamTokenService.getCurrentGroups(auth)).thenReturn(List.of("admin"));
        when(authenticatedUser.isSuperUser(any())).thenReturn(false);

        ResponseEntity<?> response = controller.SearchTeams(auth);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertFalse(getBooleanField(response.getBody(), "superUser"));
        verify(authenticatedUser).isSuperUser(any());
    }

    @Test
    void getPermissions_grantsAnnouncementAndSuperUserFlagsWhenAuthenticatedUserIsSuperUser() {
        JwtAuthenticationToken auth = createJwtAuth();
        UUID orgId = UUID.randomUUID();
        when(teamTokenService.getCurrentGroups(auth)).thenReturn(List.of("admin"));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(orgId), eq(List.of("admin")))).thenReturn(List.of());
        when(authenticatedUser.isSuperUser(any())).thenReturn(true);

        ResponseEntity<?> response = controller.getPermissions(auth, orgId.toString());

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertTrue(getBooleanField(response.getBody(), "superUser"));
        assertTrue(getBooleanField(response.getBody(), "manageAnnouncements"));
        assertTrue(getBooleanField(response.getBody(), "managePolicies"));
    }

    @Test
    void getPermissions_usesTeamAnnouncementPermissionWhenNotSuperUser() {
        JwtAuthenticationToken auth = createJwtAuth();
        UUID orgId = UUID.randomUUID();
        Team team = new Team();
        team.setName("DEV_TEAM");
        team.setRole("write");
        when(teamTokenService.getCurrentGroups(auth)).thenReturn(List.of("DEV_TEAM"));
        when(teamRepository.findAllByOrganizationIdAndNameIn(eq(orgId), eq(List.of("DEV_TEAM"))))
                .thenReturn(List.of(team));
        when(authenticatedUser.isSuperUser(any())).thenReturn(false);
        when(rbacService.canManageAnnouncements(team)).thenReturn(false);
        when(rbacService.canManageWorkspace(team)).thenReturn(true);

        ResponseEntity<?> response = controller.getPermissions(auth, orgId.toString());

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertFalse(getBooleanField(response.getBody(), "superUser"));
        assertFalse(getBooleanField(response.getBody(), "manageAnnouncements"));
        assertTrue(getBooleanField(response.getBody(), "manageWorkspace"));
    }

    private static boolean getBooleanField(Object target, String fieldName) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.getBoolean(target);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}

