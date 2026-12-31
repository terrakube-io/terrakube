package io.terrakube.api.plugin.vcs.controller;

import io.terrakube.api.plugin.http.TerrakubeApiExceptionHandler;
import io.terrakube.api.plugin.vcs.VcsOAuthStateService;
import io.terrakube.api.plugin.vcs.VcsUrlPolicy;
import io.terrakube.api.plugin.vcs.discovery.VcsDiscoveryNotSupportedException;
import io.terrakube.api.plugin.vcs.discovery.VcsGroupSummary;
import io.terrakube.api.plugin.vcs.discovery.VcsRepositoryDiscoveryFacade;
import io.terrakube.api.plugin.vcs.discovery.VcsRepositoryPage;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.vcs.Vcs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class VcsRepositoryControllerTest {

    VcsRepositoryDiscoveryFacade discoveryFacade;
    VcsRepository vcsRepository;
    VcsRepositoryController subject;
    MockMvc mockMvc;

    final UUID vcsId = UUID.randomUUID();

    @BeforeEach
    void setup() {
        discoveryFacade = mock(VcsRepositoryDiscoveryFacade.class);
        vcsRepository = mock(VcsRepository.class);
        subject = new VcsRepositoryController(discoveryFacade, vcsRepository, mock(VcsOAuthStateService.class),
                new VcsUrlPolicy("https://terrakube.test", false, new MockEnvironment()));
        mockMvc = MockMvcBuilders.standaloneSetup(subject)
                .setControllerAdvice(new TerrakubeApiExceptionHandler())
                .build();
    }

    private Vcs vcs() {
        Vcs vcs = new Vcs();
        vcs.setId(vcsId);
        return vcs;
    }

    @Test
    void listGroupsReturns404WhenVcsMissing() {
        when(vcsRepository.findById(vcsId)).thenReturn(Optional.empty());

        ResponseEntity<List<VcsGroupSummary>> response = subject.listGroups(vcsId.toString());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void listGroupsReturnsFacadeResult() {
        Vcs vcs = vcs();
        when(vcsRepository.findById(vcsId)).thenReturn(Optional.of(vcs));
        List<VcsGroupSummary> groups = Collections.singletonList(VcsGroupSummary.builder().id("a").name("a").build());
        when(discoveryFacade.listGroups(vcs)).thenReturn(groups);

        ResponseEntity<List<VcsGroupSummary>> response = subject.listGroups(vcsId.toString());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo(groups);
    }

    @Test
    void listGroupsReturns422WhenDiscoveryNotSupported() throws Exception {
        Vcs vcs = vcs();
        when(vcsRepository.findById(vcsId)).thenReturn(Optional.of(vcs));
        when(discoveryFacade.listGroups(vcs)).thenThrow(new VcsDiscoveryNotSupportedException("nope"));

        mockMvc.perform(get("/vcs/v1/{vcsId}/groups", vcsId))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value("nope"));
    }

    @Test
    void listGroupsReturns500OnUnexpectedError() throws Exception {
        Vcs vcs = vcs();
        when(vcsRepository.findById(vcsId)).thenReturn(Optional.of(vcs));
        when(discoveryFacade.listGroups(vcs)).thenThrow(new RuntimeException("boom"));

        mockMvc.perform(get("/vcs/v1/{vcsId}/groups", vcsId))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred"));
    }

    @Test
    void listRepositoriesReturns404WhenVcsMissing() {
        when(vcsRepository.findById(vcsId)).thenReturn(Optional.empty());

        ResponseEntity<VcsRepositoryPage> response = subject.listRepositories(vcsId.toString(), "group", "", 1);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void listRepositoriesReturnsFacadeResult() {
        Vcs vcs = vcs();
        when(vcsRepository.findById(vcsId)).thenReturn(Optional.of(vcs));
        VcsRepositoryPage page = VcsRepositoryPage.builder().items(Collections.emptyList()).page(1).hasMore(false).build();
        when(discoveryFacade.listRepositories(vcs, "group", "search", 1)).thenReturn(page);

        ResponseEntity<VcsRepositoryPage> response = subject.listRepositories(vcsId.toString(), "group", "search", 1);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo(page);
    }

    @Test
    void listRepositoriesReturns422WhenDiscoveryNotSupported() throws Exception {
        Vcs vcs = vcs();
        when(vcsRepository.findById(vcsId)).thenReturn(Optional.of(vcs));
        when(discoveryFacade.listRepositories(vcs, "group", "", 1)).thenThrow(new VcsDiscoveryNotSupportedException("nope"));

        mockMvc.perform(get("/vcs/v1/{vcsId}/repositories", vcsId).param("group", "group"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value("nope"));
    }

    @Test
    void listRepositoriesReturns500OnUnexpectedError() throws Exception {
        Vcs vcs = vcs();
        when(vcsRepository.findById(vcsId)).thenReturn(Optional.of(vcs));
        when(discoveryFacade.listRepositories(vcs, "group", "", 1)).thenThrow(new RuntimeException("boom"));

        mockMvc.perform(get("/vcs/v1/{vcsId}/repositories", vcsId).param("group", "group"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred"));
    }

    @Test
    void aRequestSpringMvcRefusesKeepsItsStatus() throws Exception {
        mockMvc.perform(get("/vcs/v1/{vcsId}/repositories", vcsId).param("group", "group").param("page", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        mockMvc.perform(get("/vcs/v1/{vcsId}/repositories", vcsId))
                .andExpect(status().isBadRequest());
    }
}
