package io.terrakube.registry.service.module;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.generic.Resource;
import io.terrakube.client.model.organization.team.OrganizationData;
import io.terrakube.client.model.organization.team.Relationships;
import io.terrakube.client.model.organization.team.Team;
import io.terrakube.client.model.organization.team.TeamAttributes;
import io.terrakube.client.model.response.Response;
import io.terrakube.client.security.CallerClassification;
import io.terrakube.client.security.CallerType;
import io.terrakube.registry.plugin.storage.StorageUnavailableException;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Address;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Connection;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Consumer;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Data;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Edge;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Grant;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Group;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.MemberWorkspace;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.MembershipData;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.MembershipResult;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.PageInfo;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.PublishedModule;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Publisher;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Query;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Release;
import io.terrakube.registry.service.module.RegistryModuleCatalogClient.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SharedModulePaginationTest {
    private static final Address ADDRESS = new Address("publisher", "network", "aws");
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID MODULE = UUID.randomUUID();
    private static final Grant GRANT = new Grant(UUID.randomUUID(), UUID.randomUUID());
    private static final Release FINAL = release("1.0.2004");

    private final RegistryModuleCatalogClient api = mock(RegistryModuleCatalogClient.class);
    private final ModuleAuthorizationService authorization = mock(ModuleAuthorizationService.class);
    private final Authentication token = mock(Authentication.class);
    private final CallerClassification caller = mock(CallerClassification.class);
    private final SharedModuleAccess access = new SharedModuleAccess(api, authorization, mock(ModuleArchiveHistory.class));

    @BeforeEach
    void publisher() {
        when(authorization.moduleReader(token)).thenReturn(Optional.of(caller));
        when(caller.getCallerType()).thenReturn(CallerType.OIDC_USER);
        when(authorization.hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any())).thenReturn(true);
    }

    @Test
    void pageBoundariesCountRawRowsAndLaterPagesRecheckTheWorkingGrant() {
        var calls = ArgumentCaptor.forClass(Query.class);
        when(api.search(calls.capture())).thenAnswer(call -> {
            var variables = call.<Query>getArgument(0).variables();
            int offset = Integer.parseInt(variables.get("after"));
            if (offset != 0) {
                assertThat(variables).containsEntry("grant", "id==" + GRANT.id());
            }
            var rows = IntStream.range(offset, Math.min(offset + 500, 2005)).mapToObj(i ->
                    release(i < 500 ? "1.0." + i + "-preview.test.gabcdef123456" : "1.0." + i)).toList();
            return page(List.of(GRANT), 1, rows, 2005);
        });
        assertThat(access.versions(token, ADDRESS).orElseThrow())
                .hasSize(1505).doesNotHaveDuplicates().startsWith("1.0.500").endsWith("1.0.2004");
        assertThat(calls.getAllValues()).extracting(q -> q.variables().get("after"))
                .containsExactly("0", "500", "1000", "1500", "2000");
        assertThat(calls.getAllValues().getFirst().query()).containsSubsequence("share(", "totalRecords", "version(", "totalRecords");
        assertThat(calls.getValue().query()).containsOnlyOnce("totalRecords").containsSubsequence("version(", "totalRecords");
        verify(authorization).hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any());
    }

    @Test
    void repeatedRowsLostGrantsAndPartialGraphQlResponsesCannotBecomeShortLists() {
        var rows = IntStream.range(0, 500).mapToObj(i -> release("1.0." + i)).toList();
        var first = page(List.of(GRANT), 1, rows, 1000);
        var revoked = page(List.of(new Grant(UUID.randomUUID(), GRANT.consumerId())), List.of(FINAL));
        var partial = new Result(first.data(), List.of("Cannot paginate module_share"));
        when(api.search(any())).thenReturn(first, first, first, revoked, first, partial);
        for (int i = 0; i < 3; i++) {
            assertThat(access.versions(token, ADDRESS)).isEmpty();
        }
        verify(api, times(6)).search(any());
    }

    @Test
    void sharedListingsRejectShiftedOrUncountedFinalPages() {
        var rows = IntStream.range(0, 500).mapToObj(i -> release("1.0." + i)).toList();
        var first = page(List.of(GRANT), 1, rows, 502);
        // Removing a release before the offset moves release 500 onto the previous page.
        var shifted = page(List.of(GRANT), 1, List.of(release("1.0.501")), 501);
        var missingCount = page(List.of(GRANT), List.of(release("1.0.500"), release("1.0.501")));
        when(api.search(any())).thenReturn(first, shifted, first, missingCount);

        assertThat(access.versions(token, ADDRESS)).isEmpty();
        assertThat(access.versions(token, ADDRESS)).isEmpty();
        verify(api, times(4)).search(any());
    }

    @Test
    void changedGrantTotalsAreCheckedBeforeAcceptingTheLastConsumer() {
        var unrelated = IntStream.range(0, 500).mapToObj(i -> new Grant(UUID.randomUUID(), UUID.randomUUID())).toList();
        var first = page(unrelated, 502, List.of(FINAL), 1);
        var changed = page(List.of(GRANT), 501, List.of(FINAL), 1);
        when(api.search(any())).thenReturn(page(List.of(GRANT), List.of(FINAL)),
                first, changed, first, changed, first, changed);
        var selected = access.resolve(token, ADDRESS, FINAL.version()).orElseThrow();

        assertThat(access.versions(token, ADDRESS)).isEmpty();
        assertThat(access.resolve(token, ADDRESS, FINAL.version())).isEmpty();
        assertThat(access.redeem(ADDRESS, FINAL.version(), selected.binding())).isEmpty();
        verify(authorization).hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any());
        verify(api, times(7)).search(any());
    }

    @Test
    void ticketAndHumanCanReachTheLastConsumerBeyondTheFirstPage() {
        var unrelated = IntStream.range(0, 500).mapToObj(i -> new Grant(UUID.randomUUID(), UUID.randomUUID())).toList();
        var first = page(unrelated, 501, List.of(FINAL), 1);
        var last = page(List.of(GRANT), 501, List.of(FINAL), 1);
        when(caller.getEffectiveGroups()).thenReturn(Set.of("engineering"));
        var directory = ArgumentCaptor.forClass(Query.class);
        var others = unrelated.stream().skip(1).map(g -> consumer(g, "other")).toList();
        when(api.memberships(directory.capture())).thenReturn(teams(others), workspaces(List.of(), 0));
        var calls = ArgumentCaptor.forClass(Query.class);
        when(api.search(calls.capture())).thenReturn(first, last, first, last, first, first);
        var selected = access.resolve(token, ADDRESS, FINAL.version()).orElseThrow();
        assertThat(access.redeem(ADDRESS, FINAL.version(), selected.binding())).contains(selected);
        assertThat(access.redeem(ADDRESS, FINAL.version(), selected.binding())).isEmpty();
        assertThat(calls.getAllValues()).extracting(q -> q.variables().get("grantAfter"))
                .containsExactly("0", "500", "0", "500", "0", "500");
        assertThat(calls.getAllValues()).allSatisfy(q -> {
            assertThat(q.query()).containsOnlyOnce("totalRecords").containsSubsequence("share(", "totalRecords", "version(");
            assertThat(q.variables()).containsEntry("release", "version==1.0.2004;status!=removed");
        });
        // Two direct membership checks, one team query and one workspace query for 501 grants.
        // Neither ticket redemption should issue a membership query.
        verify(authorization, times(2)).hasLiveMembership(eq(caller), any(), any());
        assertThat(directory.getAllValues()).hasSize(2).allSatisfy(q -> {
            assertThat(q.variables().get("orgs")).contains(unrelated.getLast().consumerId().toString())
                    .doesNotContain(OWNER.toString(), unrelated.getFirst().consumerId().toString(), GRANT.consumerId().toString());
            assertThat(q.variables()).containsEntry("names", "name=in=('engineering')");
        });
    }

    @Test
    void firstMatchAndSmallGrantListsNeedNoDirectoryLookup() {
        var other = new Grant(UUID.randomUUID(), UUID.randomUUID());
        when(api.search(any())).thenReturn(page(List.of(GRANT, other, new Grant(UUID.randomUUID(), UUID.randomUUID())),
                List.of(FINAL)), page(List.of(other, GRANT), List.of(FINAL)));

        assertThat(access.versions(token, ADDRESS)).contains(List.of(FINAL.version()));
        assertThat(access.versions(token, ADDRESS)).contains(List.of(FINAL.version()));
        verify(authorization, times(3)).hasLiveMembership(eq(caller), any(), any());
        verify(api, never()).memberships(any());
    }

    @Test
    void matchingTeamIsOnlyAHintAndEveryRequestConfirmsLiveMembership() {
        when(caller.getCallerType()).thenReturn(CallerType.PAT_OR_TEAM_TOKEN);
        when(caller.getEffectiveGroups()).thenReturn(Set.of("team/platform"));
        when(api.search(any())).thenReturn(manyGrants());
        when(api.memberships(any())).thenReturn(teams(List.of(consumer(GRANT, "team/platform"))));
        when(authorization.hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any())).thenReturn(true, false);

        assertThat(access.versions(token, ADDRESS)).contains(List.of(FINAL.version()));
        assertThat(access.resolve(token, ADDRESS, FINAL.version())).isEmpty();
        verify(authorization, times(2)).hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any());
        verify(api, times(2)).memberships(any());
    }

    @Test
    void aStaleMatchDoesNotHideAnotherLiveConsumerOnThePage() {
        var stale = new Grant(UUID.randomUUID(), UUID.randomUUID());
        var grants = List.of(new Grant(UUID.randomUUID(), UUID.randomUUID()), stale, GRANT);
        when(caller.getEffectiveGroups()).thenReturn(Set.of("dev"));
        when(api.search(any())).thenReturn(page(grants, List.of(FINAL)));
        var earlier = workspace(consumer(stale, "other"), "dev");
        var repeated = workspace(consumer(stale, "other"), "dev");
        when(api.memberships(any())).thenReturn(
                teams(List.of(consumer(stale, "dev"), consumer(GRANT, "dev"))),
                teams(List.of(consumer(stale, "other"), consumer(GRANT, "other"))),
                workspaces(List.of(earlier, repeated, workspace(consumer(GRANT, "other"), "dev")), 3));

        assertThat(access.versions(token, ADDRESS)).contains(List.of(FINAL.version()));
        assertThat(access.resolve(token, ADDRESS, FINAL.version()).orElseThrow().grantId()).isEqualTo(GRANT.id());
        verify(authorization, times(2)).hasLiveMembership(eq(caller), eq(stale.consumerId().toString()), any());
        verify(authorization, times(2)).hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any());
    }

    @Test
    void truncatedAccessCannotExcludeAnExactGroupBeyondTheFirstFiveHundredRows() {
        when(caller.getEffectiveGroups()).thenReturn(Set.of("division#500"));
        when(api.search(any())).thenReturn(manyGrants());
        var owner = consumer(GRANT, "other");
        var full = new MemberWorkspace(UUID.randomUUID(), edges(List.of(owner)), fullPage(501));
        var other = workspace(owner, "other");
        var last = new MemberWorkspace(full.id(), full.organization(), groups(List.of(group("division#500")), 501));
        var accessRows = workspaces(List.of(full, other), 2);
        var next = workspaces(List.of(last), 1);
        var calls = ArgumentCaptor.forClass(Query.class);
        var single = workspaces(List.of(full), 1);
        when(api.memberships(calls.capture())).thenReturn(teams(List.of(owner)), accessRows, single, next,
                teams(List.of(owner)), accessRows, single, next);
        when(authorization.hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any())).thenReturn(true, false);

        assertThat(access.versions(token, ADDRESS)).contains(List.of(FINAL.version()));
        assertThat(access.versions(token, ADDRESS)).isEmpty();
        assertThat(calls.getAllValues()).extracting(q -> q.variables().get("start"))
                .containsExactly("0", "0", "0", "500", "0", "0", "0", "500");
        assertThat(calls.getValue().variables()).containsEntry("start", "500").containsEntry("after", "0")
                .containsEntry("orgs", "organization.id=in=(" + GRANT.consumerId() + ");id=in=(" + full.id() + ")");
        verify(authorization, times(2)).hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any());
    }

    @Test
    void manyLargeTeamListsUseOneMoreBatchAndOnlyTheExactMatchIsRechecked() {
        var grants = new java.util.ArrayList<Grant>();
        var first = new java.util.ArrayList<Consumer>();
        var last = new java.util.ArrayList<Consumer>();
        grants.add(new Grant(UUID.randomUUID(), UUID.randomUUID()));
        for (int i = 0; i < 12; i++) {
            var grant = i == 11 ? GRANT : new Grant(UUID.randomUUID(), UUID.randomUUID());
            grants.add(grant);
            first.add(new Consumer(grant.consumerId(), false, fullPage(501)));
            var tail = group(grant.equals(GRANT) ? "division#500" : "other");
            last.add(new Consumer(grant.consumerId(), false, groups(List.of(tail), 501)));
        }
        when(caller.getEffectiveGroups()).thenReturn(Set.of("division#500"));
        when(api.search(any())).thenReturn(page(grants, List.of(FINAL)));
        var calls = ArgumentCaptor.forClass(Query.class);
        when(api.memberships(calls.capture())).thenReturn(teams(first), teams(last));

        assertThat(access.versions(token, ADDRESS)).contains(List.of(FINAL.version()));
        assertThat(calls.getAllValues()).extracting(q -> q.variables().get("start")).containsExactly("0", "500");
        verify(authorization, times(2)).hasLiveMembership(eq(caller), any(), any());
    }

    @Test
    void changedTotalsMissingOrRepeatedGroupIdsAndMovedWorkspacesFailClosed() {
        when(caller.getEffectiveGroups()).thenReturn(Set.of("division#500"));
        when(api.search(any())).thenReturn(manyGrants());
        var owner = consumer(GRANT, "other");
        var full = new MemberWorkspace(UUID.randomUUID(), edges(List.of(owner)), fullPage(501));
        var target = group("division#500");
        var duplicate = new Group(full.access().edges().getFirst().node().id(), target.name());
        var missing = new Group(null, target.name());
        for (var bad : List.of(
                new MemberWorkspace(full.id(), full.organization(), groups(List.of(target), 500)),
                new MemberWorkspace(full.id(), full.organization(), groups(List.of(duplicate), 501)),
                new MemberWorkspace(full.id(), full.organization(), groups(List.of(missing), 501)),
                new MemberWorkspace(UUID.randomUUID(), full.organization(), groups(List.of(target), 501)))) {
            when(api.memberships(any())).thenReturn(teams(List.of(owner)), workspaces(List.of(full), 1),
                    workspaces(List.of(bad), 1));
            assertThat(access.versions(token, ADDRESS)).isEmpty();
        }
        verify(authorization, never()).hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any());
    }

    @Test
    void widespreadStaleMembershipsFailClosedWithoutPerConsumerRechecks() {
        var grants = IntStream.range(0, 500).mapToObj(i -> new Grant(UUID.randomUUID(), UUID.randomUUID())).toList();
        when(caller.getEffectiveGroups()).thenReturn(Set.of("dev"));
        when(api.search(any())).thenReturn(page(grants, 500, List.of(FINAL), 1));
        when(api.memberships(any())).thenReturn(teams(grants.stream().skip(1).map(g -> consumer(g, "dev")).toList()));

        assertThat(access.versions(token, ADDRESS)).isEmpty();
        verify(authorization, times(9)).hasLiveMembership(eq(caller), any(), any());
        verify(api).memberships(any());
    }

    @Test
    void workspaceOnlyMembershipCanBeOnTheSecondPageAndUnusualGroupsStayOutOfFilters() {
        String name = "team's group,dev";
        when(caller.getCallerType()).thenReturn(CallerType.FEDERATED);
        when(caller.getEffectiveGroups()).thenReturn(Set.of(name));
        when(api.search(any())).thenReturn(manyGrants());
        var owner = consumer(GRANT, "other");
        var first = IntStream.range(0, 500).mapToObj(i -> workspace(owner, "other")).toList();
        var calls = ArgumentCaptor.forClass(Query.class);
        when(api.memberships(calls.capture())).thenReturn(teams(List.of(owner)), workspaces(first, 501),
                workspaces(List.of(workspace(owner, name)), 501));

        assertThat(access.resolve(token, ADDRESS, FINAL.version()).orElseThrow().grantId()).isEqualTo(GRANT.id());
        assertThat(calls.getAllValues()).extracting(q -> q.variables().get("after")).containsExactly(null, "0", "500");
        assertThat(calls.getAllValues()).allSatisfy(q -> {
            assertThat(q.variables()).containsEntry("names", "id=isnull=false");
            assertThat(q.query()).doesNotContain(name);
        });
        assertThat(calls.getValue().variables()).containsEntry("orgs", "organization.id=in=(" + GRANT.consumerId() + ")");
        verify(authorization).hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any());
    }

    @Test
    void disabledOrUnrelatedConsumersCaseDifferencesAndPartialResponsesCannotSelectAGrant() {
        when(caller.getEffectiveGroups()).thenReturn(Set.of("dev"));
        when(api.search(any())).thenReturn(manyGrants());
        var disabled = new Consumer(GRANT.consumerId(), true, groups(List.of(group("dev")), 1));
        var other = consumer(new Grant(UUID.randomUUID(), UUID.randomUUID()), "dev");
        var enabled = consumer(GRANT, "DEV");
        var partial = new MembershipResult(teams(List.of(consumer(GRANT, "dev"))).data(), List.of("error"));
        when(api.memberships(any())).thenReturn(teams(List.of(disabled, other)), partial, teams(List.of(enabled)),
                workspaces(List.of(workspace(other, "dev"), workspace(disabled, "dev"), workspace(enabled, "DEV")), 3));

        for (int i = 0; i < 3; i++) {
            assertThat(access.versions(token, ADDRESS)).isEmpty();
        }
        verify(api, times(4)).memberships(any());
        verify(authorization, never()).hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any());
    }

    @Test
    void shiftedWorkspacePagesCannotSelectAConsumer() {
        when(caller.getEffectiveGroups()).thenReturn(Set.of("dev"));
        when(api.search(any())).thenReturn(manyGrants());
        var owner = consumer(GRANT, "other");
        var first = IntStream.range(0, 500).mapToObj(i -> workspace(owner, "other")).toList();
        when(api.memberships(any())).thenReturn(teams(List.of(owner)), workspaces(first, 502),
                workspaces(List.of(workspace(owner, "dev")), 501));

        assertThat(access.versions(token, ADDRESS)).isEmpty();
        verify(authorization, never()).hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any());
    }

    @Test
    void runnerAndArchiveRecheckAreBoundToOneConsumerAndOneGrant() {
        when(caller.getCallerType()).thenReturn(CallerType.WORKSPACE_EXECUTOR);
        when(caller.getOrganizationId()).thenReturn(GRANT.consumerId().toString());
        var calls = ArgumentCaptor.forClass(Query.class);
        when(api.search(calls.capture())).thenReturn(page(List.of(GRANT), List.of(FINAL)));
        var selected = access.resolve(token, ADDRESS, FINAL.version()).orElseThrow();
        assertThat(access.redeem(ADDRESS, FINAL.version(), selected.binding(), selected.grantId())).contains(selected);
        assertThat(calls.getAllValues().getFirst().variables()).containsEntry("grant", "consumerId==" + GRANT.consumerId());
        assertThat(calls.getAllValues().getLast().variables()).containsEntry("grant", "id==" + GRANT.id());
        assertThat(calls.getAllValues()).allSatisfy(q -> assertThat(q.query()).doesNotContain("totalRecords"));
        verify(api, never()).memberships(any());
        verify(authorization).hasLiveMembership(eq(caller), eq(GRANT.consumerId().toString()), any());
    }

    @Test
    void publisherNeedsOnlyGrantPresenceAndCannotFallBackOnAnOlderApiError() {
        var calls = ArgumentCaptor.forClass(Query.class);
        var current = page(List.of(GRANT), List.of(FINAL));
        when(api.search(calls.capture())).thenReturn(current, new Result(current.data(), List.of("Cannot paginate module_share")));
        assertThat(access.publication("publisher", "network", "aws", FINAL.version()).orElseThrow().tag()).isNotNull();
        assertThat(calls.getValue().variables()).containsEntry("grantLimit", "1").containsEntry("release", "version==1.0.2004");
        assertThat(calls.getValue().query()).doesNotContain("totalRecords");
        assertThatThrownBy(() -> access.publication("publisher", "network", "aws", FINAL.version()))
                .isInstanceOf(StorageUnavailableException.class);
    }

    @Test
    void aSingleGrantCanReachTeam501ButOnlyWhileTheSdkReadsTheSameLiveTeam() {
        var sdk = mock(TerrakubeClient.class);
        var live = liveAccess(sdk);
        UUID org = GRANT.consumerId();
        var match = group("Division, O'Neil (engineering)");
        var user = reader(match.name());
        var first = new Consumer(org, false, fullPage(501));
        var last = new Consumer(org, false, groups(List.of(match), 501));
        when(sdk.getAllTeams(org.toString())).thenReturn(sdkPage(org, 500));
        var requests = ArgumentCaptor.forClass(Query.class);
        when(api.memberships(requests.capture())).thenReturn(teams(List.of(first)), teams(List.of(last)),
                teams(List.of(first)), teams(List.of(last)));
        when(api.team(org, match.id())).thenReturn(sdkTeams(List.of(team(org, match))), sdkTeams(List.of()));

        assertThat(live.versions(user, ADDRESS)).contains(List.of(FINAL.version()));
        assertThat(live.versions(user, ADDRESS)).isEmpty();

        verify(sdk, times(2)).getAllTeams(org.toString());
        verify(api, times(2)).team(org, match.id());
        assertThat(requests.getAllValues()).allSatisfy(query -> assertThat(query.variables())
                .containsEntry("orgs", "id==" + org + ";disabled==false").containsEntry("names", "id=isnull=false"));
        assertThat(requests.getAllValues()).extracting(q -> q.variables().get("start"))
                .containsExactly("0", "500", "0", "500");
    }

    @Test
    void verifyTheBatchedCandidateByIdWithoutRepeatingTheDirectoryQuery() {
        var sdk = mock(TerrakubeClient.class);
        var live = liveAccess(sdk);
        var org = GRANT.consumerId();
        var match = group("engineering");
        when(api.search(any())).thenReturn(manyGrants());
        when(sdk.getAllTeams(any())).thenReturn(sdkTeams(List.of()));
        when(sdk.getAllTeams(org.toString())).thenReturn(sdkPage(org, 500));
        when(api.memberships(any())).thenReturn(teams(List.of(new Consumer(org, false, groups(List.of(match), 1)))));
        when(api.team(org, match.id())).thenReturn(sdkTeams(List.of(team(org, match))));

        assertThat(live.versions(reader(match.name()), ADDRESS)).contains(List.of(FINAL.version()));
        verify(api).memberships(any());
        verify(api).team(org, match.id());
    }

    @Test
    void incompleteOrMisScopedTeamPagesCannotProduceACandidate() {
        var sdk = mock(TerrakubeClient.class);
        var live = liveAccess(sdk);
        UUID org = GRANT.consumerId();
        var user = reader("engineering");
        var match = groups(List.of(group("engineering")), 1);
        when(sdk.getAllTeams(org.toString())).thenReturn(sdkPage(org, 500));
        when(api.memberships(any())).thenReturn(
                teams(List.of(new Consumer(OWNER, false, match))),
                teams(List.of(new Consumer(org, true, match))),
                teams(List.of(new Consumer(org, false, new Connection<>(match.edges())))),
                new MembershipResult(null, List.of("partial")));
        for (int attempt = 0; attempt < 4; attempt++) {
            assertThat(live.versions(user, ADDRESS)).isEmpty();
        }
        verify(api, never()).team(any(), any());
    }

    @Test
    void rejectForeignRenamedMissingOrAmbiguousTeamsEvenIfTheDirectoryMatched() {
        var sdk = mock(TerrakubeClient.class);
        var live = liveAccess(sdk);
        UUID org = GRANT.consumerId();
        var match = group("engineering");
        var user = reader(match.name());
        var expected = team(org, match);
        when(sdk.getAllTeams(org.toString())).thenReturn(sdkPage(org, 500));
        when(api.memberships(any())).thenReturn(teams(List.of(new Consumer(org, false, groups(List.of(match), 1)))));
        when(api.team(org, match.id())).thenReturn(
                sdkTeams(List.of(team(OWNER, match))),
                sdkTeams(List.of(team(org, group(match.name())))),
                sdkTeams(List.of(team(org, new Group(match.id(), "old-team")))),
                sdkTeams(List.of(expected, expected)),
                sdkTeams(List.of()))
                .thenThrow(new IllegalStateException("unavailable"));

        for (int attempt = 0; attempt < 6; attempt++) {
            assertThat(live.resolve(user, ADDRESS, FINAL.version())).isEmpty();
        }
        verify(api, times(6)).team(org, match.id());
    }

    @Test
    void neitherAShortPageNorAnExistingTeamMatchNeedsRecovery() {
        var sdk = mock(TerrakubeClient.class);
        var live = liveAccess(sdk);
        UUID org = GRANT.consumerId();
        var user = reader("department-499");
        when(sdk.getAllTeams(org.toString())).thenReturn(sdkPage(org, 499), sdkPage(org, 500));
        assertThat(live.versions(user, ADDRESS)).isEmpty();
        assertThat(live.versions(user, ADDRESS)).contains(List.of(FINAL.version()));
        verify(api, never()).memberships(any());
        verify(api, never()).team(any(), any());
    }

    private SharedModuleAccess liveAccess(TerrakubeClient sdk) {
        when(api.search(any())).thenReturn(page(List.of(GRANT), List.of(FINAL)));
        var service = new ModuleAuthorizationService(null, sdk, "https://dex.example.org", "owners", "DEX");
        return new SharedModuleAccess(api, service, mock(ModuleArchiveHistory.class));
    }

    private static Authentication reader(String group) {
        var jwt = Jwt.withTokenValue("reader").header("alg", "RS256").issuer("https://dex.example.org")
                .subject("test-reader").claim("groups", List.of(group)).build();
        return new JwtAuthenticationToken(jwt, List.of());
    }

    private static Response<List<Team>> sdkPage(UUID org, int size) {
        return sdkTeams(IntStream.range(0, size).mapToObj(i -> team(org, group("department-" + i))).toList());
    }

    private static Response<List<Team>> sdkTeams(List<Team> teams) {
        var result = new Response<List<Team>>();
        result.setData(teams);
        return result;
    }

    private static Team team(UUID org, Group group) {
        var organization = new Resource();
        organization.setType("organization");
        organization.setId(org.toString());
        var data = new OrganizationData();
        data.setData(organization);
        var relationships = new Relationships();
        relationships.setOrganization(data);
        var attributes = new TeamAttributes();
        attributes.setName(group.name());
        var team = new Team();
        team.setId(group.id().toString());
        team.setType("team");
        team.setAttributes(attributes);
        team.setRelationships(relationships);
        return team;
    }

    private static Release release(String version) {
        return new Release(UUID.randomUUID(), version, "active", "v" + version, "a".repeat(40), null, null);
    }

    private static Result manyGrants() {
        return page(List.of(new Grant(UUID.randomUUID(), UUID.randomUUID()),
                new Grant(UUID.randomUUID(), UUID.randomUUID()), GRANT), List.of(FINAL));
    }

    private static Consumer consumer(Grant grant, String team) {
        return new Consumer(grant.consumerId(), false, groups(List.of(group(team)), 1));
    }

    private static Group group(String name) {
        return new Group(UUID.randomUUID(), name);
    }

    private static Connection<Group> groups(List<Group> groups, int count) {
        return new Connection<>(edges(groups).edges(), new PageInfo(count));
    }

    private static Connection<Group> fullPage(int total) {
        return groups(IntStream.range(0, 500).mapToObj(i -> group("division#" + i)).toList(), total);
    }

    private static MembershipResult teams(List<Consumer> consumers) {
        return new MembershipResult(new MembershipData(edges(consumers), null), List.of());
    }

    private static MemberWorkspace workspace(Consumer owner, String access) {
        return new MemberWorkspace(UUID.randomUUID(), edges(List.of(owner)), groups(List.of(group(access)), 1));
    }

    private static MembershipResult workspaces(List<MemberWorkspace> items, int count) {
        var page = new Connection<>(edges(items).edges(), new PageInfo(count));
        return new MembershipResult(new MembershipData(null, page), List.of());
    }

    private static Result page(List<Grant> grants, List<Release> versions) {
        return page(grants, null, versions, null);
    }

    private static Result page(List<Grant> grants, Integer grantCount, List<Release> versions, Integer versionCount) {
        var module = new PublishedModule(MODULE, "network", "aws", null, null,
                new Connection<>(edges(grants).edges(), grantCount == null ? null : new PageInfo(grantCount)),
                new Connection<>(edges(versions).edges(), versionCount == null ? null : new PageInfo(versionCount)));
        return new Result(new Data(edges(List.of(new Publisher(OWNER, "publisher", edges(List.of(module)))))), List.of());
    }

    private static <T> Connection<T> edges(List<T> items) {
        return new Connection<>(items.stream().map(Edge::new).toList());
    }
}
