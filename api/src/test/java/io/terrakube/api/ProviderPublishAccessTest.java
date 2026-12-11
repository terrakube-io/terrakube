package io.terrakube.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.api.plugin.provider.publish.TestRelease;
import io.terrakube.api.plugin.token.pat.PatService;
import io.terrakube.api.plugin.token.team.TeamTokenService;
import io.terrakube.api.repository.PatRepository;
import io.terrakube.api.rs.provider.Provider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/** Who may publish: personal and team tokens with "manage providers" in the organization, nobody else. */
class ProviderPublishAccessTest extends ProviderPublishTestBase {

    private static final String AWS_ORGANIZATION_ID = "3a130a1c-d96f-4f99-83b8-58d472567e3a";

    @Autowired
    TeamTokenService teamTokenService;

    @Autowired
    PatService patService;

    @Autowired
    PatRepository patRepository;

    private byte[] checksumsOf(Provider provider) {
        TestRelease release = new TestRelease(provider.getName(), "1.0.0", signer, "linux_amd64");
        return release.file(release.checksumsName());
    }

    private String checksumsName(Provider provider) {
        return "terraform-provider-" + provider.getName() + "_1.0.0_SHA256SUMS";
    }

    @Test
    void personalAndTeamTokensWithManageProvidersCanPublish() {
        Provider viaPat = hostedProvider();
        upload(generatePAT(MANAGER), viaPat.getName(), "1.0.0", checksumsName(viaPat), checksumsOf(viaPat))
                .statusCode(HttpStatus.CREATED.value());

        Provider viaTeamToken = hostedProvider();
        String teamToken = teamTokenService.createToken(1, 0, 0, "release pipeline", MANAGER, "test@terrakube.io");
        upload(teamToken, viaTeamToken.getName(), "1.0.0", checksumsName(viaTeamToken), checksumsOf(viaTeamToken))
                .statusCode(HttpStatus.CREATED.value());
    }

    @Test
    void teamTokenWithoutManageProvidersCannotPublish() {
        Provider provider = hostedProvider();
        String teamToken = teamTokenService.createToken(1, 0, 0, "read only", VIEWER, "test@terrakube.io");
        upload(teamToken, provider.getName(), "1.0.0", checksumsName(provider), checksumsOf(provider))
                .statusCode(HttpStatus.FORBIDDEN.value())
                .body("errors[0].detail", not(containsString(provider.getName())));
        assertThat(versionRepository.findAllByProviderId(provider.getId())).isEmpty();
    }

    @Test
    void revokedTokenCannotPublish() throws JsonProcessingException {
        Provider provider = hostedProvider();
        String token = generatePAT(MANAGER);
        String payload = new String(java.util.Base64.getUrlDecoder().decode(token.split("\\.")[1]),
                java.nio.charset.StandardCharsets.UTF_8);
        String jti = new ObjectMapper().readTree(payload).get("jti").asText();
        var pat = patRepository.findById(UUID.fromString(jti)).orElseThrow();
        pat.setDeleted(true);
        patRepository.saveAndFlush(pat);

        upload(token, provider.getName(), "1.0.0", checksumsName(provider), checksumsOf(provider))
                .statusCode(HttpStatus.UNAUTHORIZED.value());
        assertThat(versionRepository.findAllByProviderId(provider.getId())).isEmpty();
    }

    @Test
    void managerOfAnotherOrganizationCannotPublish() {
        Provider provider = new Provider();
        provider.setName(uniqueName("aws-hosted"));
        provider.setOrganization(organizationRepository.findById(UUID.fromString(AWS_ORGANIZATION_ID)).orElseThrow());
        provider.setHosted(true);
        provider = providerRepository.saveAndFlush(provider);

        // AZURE_DEVELOPERS manages providers in "simple" but has no team in "aws".
        io.restassured.RestAssured.given().header("Authorization", "Bearer " + generatePAT("AZURE_DEVELOPERS"))
                .contentType("application/octet-stream").body(checksumsOf(provider))
                .when().put("/provider/v1/organization/aws/provider/" + provider.getName() + "/version/1.0.0/file/"
                        + checksumsName(provider))
                .then().statusCode(HttpStatus.FORBIDDEN.value())
                .body("errors[0].detail", not(containsString(provider.getName())));
        assertThat(versionRepository.findAllByProviderId(provider.getId())).isEmpty();
    }
}
