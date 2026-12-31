package io.terrakube.api.plugin.scheduler.job.tcl.executor;

import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import io.terrakube.api.plugin.vcs.OAuthUnavailableException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.terrakube.api.plugin.routing.PublicUrls;
import io.terrakube.common.routing.RemoteContentSource;
import io.terrakube.api.plugin.scheduler.job.tcl.model.Command;
import io.terrakube.api.plugin.scheduler.job.tcl.model.Flow;
import io.terrakube.api.plugin.scheduler.job.tcl.model.FlowType;
import io.terrakube.api.plugin.scheduler.job.tcl.model.ImportCommands;
import io.terrakube.api.plugin.token.dynamic.DynamicCredentialsException;
import io.terrakube.api.plugin.vcs.TokenService;
import io.terrakube.api.plugin.vcs.provider.exception.VcsTokenAcquisitionException;
import io.terrakube.api.repository.AddressRepository;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.VariableRepository;
import io.terrakube.api.repository.WorkspaceRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.agent.Agent;
import io.terrakube.api.rs.collection.item.Item;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.ssh.Ssh;
import io.terrakube.api.rs.ssh.SshType;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsConnectionType;
import io.terrakube.api.rs.vcs.VcsType;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.parameters.Category;
import io.terrakube.api.rs.workspace.parameters.Variable;
import io.terrakube.api.rs.job.address.Address;
import io.terrakube.api.rs.job.address.AddressType;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.ArgumentCaptor;
import io.terrakube.api.plugin.execution.JobVariablesService;
import io.terrakube.api.plugin.scheduler.job.tcl.executor.persistent.PersistentExecutorService;
import io.terrakube.api.repository.GlobalVarRepository;
import io.terrakube.api.repository.SshRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.VcsRepository;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ExecutorServiceTest {

    @Mock
    private VariableRepository variableRepository;

    @Mock
    private WorkspaceRepository workspaceRepository;

    @Mock
    private AddressRepository addressRepository;

    @Mock
    private JobRepository jobRepository;

    @Mock
    private TokenService tokenService;

    @Mock private GlobalVarRepository globalVarRepository;
    @Mock private CollectionResolutionService collectionResolutionService;
    @Mock private StepRepository stepRepository;
    @Mock private SshRepository sshRepository;
    @Mock private VcsRepository vcsRepository;
    @Mock private PersistentExecutorService persistentExecutorService;
    @Mock private io.terrakube.api.plugin.scheduler.job.tcl.executor.ephemeral.EphemeralExecutorService ephemeralExecutorService;
    @Mock private io.terrakube.api.plugin.token.dynamic.DynamicCredentialsService dynamicCredentialsService;
    @Mock private io.terrakube.api.plugin.scheduler.ExecutionLease lease;
    @Spy private JobVariablesService jobVariablesService = new JobVariablesService(encryption(), new com.fasterxml.jackson.databind.ObjectMapper());

    private static io.terrakube.api.plugin.security.encryption.EncryptionService encryption() {
        var encryption = new io.terrakube.api.plugin.security.encryption.EncryptionService();
        org.springframework.test.util.ReflectionTestUtils.setField(encryption, "internalToken", "test-key-for-job-variable-encryption");
        return encryption;
    }

    @InjectMocks
    private ExecutorService executorService;

    private Workspace workspace;
    private Job job;

    @BeforeEach
    void setUp() {
        executorService.publicUrls = new PublicUrls("", "localhost", "", "");

        workspace = new Workspace();
        workspace.setName("my-workspace");

        job = new Job();
        job.setId(42);
        job.setWorkspace(workspace);
    }

    private Flow flow(FlowType type) {
        Flow flow = new Flow();
        flow.setType(type.name());
        return flow;
    }

    @Test
    void shouldUsePersistentExecutorWhenEphemeralExecutorFlagIsMissing() {
        assertThat(ExecutorService.isEphemeralExecutorEnabled(Map.of())).isFalse();
    }

    @Test
    void shouldUseEphemeralExecutorWhenEphemeralExecutorFlagIsEnabled() {
        assertThat(ExecutorService.isEphemeralExecutorEnabled(
                Map.of("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR", "1"))).isTrue();
    }

    @Test
    void shouldUsePersistentExecutorWhenEphemeralExecutorFlagIsDisabled() {
        assertThat(ExecutorService.isEphemeralExecutorEnabled(
                Map.of("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR", "0"))).isFalse();
    }

    @Test
    void planArtifactsComeFromTheTemplateWhenTheWorkspaceDoesNotSetThem() {
        assertThat(ExecutorService.resolveArtifactPatterns(List.of("build/**"), Map.of("AWS_REGION", "eu-west-1")))
                .containsExactly("build/**");
        assertThat(ExecutorService.resolveArtifactPatterns(null, Map.of())).isNull();
    }

    @Test
    void aWorkspaceVariableReplacesTheTemplateArtifacts() {
        assertThat(ExecutorService.resolveArtifactPatterns(List.of("build/**"),
                Map.of("TERRAKUBE_PLAN_ARTIFACTS", "dist/*.zip\nlayers/**")))
                .containsExactly("dist/*.zip\nlayers/**");
    }

    @Test
    void aWorkspaceVariableWorksWithoutAnyTemplateArtifacts() {
        assertThat(ExecutorService.resolveArtifactPatterns(null, Map.of("TERRAKUBE_PLAN_ARTIFACTS", "build/**")))
                .containsExactly("build/**");
    }

    @Test
    void anEmptyWorkspaceVariableSwitchesTheTemplateArtifactsOff() {
        assertThat(ExecutorService.resolveArtifactPatterns(List.of("build/**"), Map.of("TERRAKUBE_PLAN_ARTIFACTS", "  ")))
                .isEmpty();
    }

    @Test
    void shouldRouteTerraformAndEnvVariablesToTheirRespectiveMaps() throws ExecutionException {
        Variable terraformVariable = new Variable();
        terraformVariable.setKey("instance_type");
        terraformVariable.setValue("t3.micro");
        terraformVariable.setCategory(Category.TERRAFORM);

        Variable envVariable = new Variable();
        envVariable.setKey("AWS_REGION");
        envVariable.setValue("us-east-1");
        envVariable.setCategory(Category.ENV);

        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(terraformVariable, envVariable)));

        HashMap<String, String> terraformVariables = new HashMap<>();
        HashMap<String, String> environmentVariables = new HashMap<>();
        executorService.splitWorkspaceVariablesByCategory(job, terraformVariables, environmentVariables);

        assertThat(terraformVariables).containsEntry("instance_type", "t3.micro");
        assertThat(environmentVariables).containsEntry("AWS_REGION", "us-east-1");
    }

    @Test
    void shouldFailClearlyWithWorkspaceAndKeyWhenCategoryIsNull() {
        Variable malformedVariable = new Variable();
        malformedVariable.setKey("LEGACY_VAR");
        malformedVariable.setValue("super-secret");
        malformedVariable.setCategory(null);

        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(malformedVariable)));

        assertThatThrownBy(() -> executorService.splitWorkspaceVariablesByCategory(job, new HashMap<>(), new HashMap<>()))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("my-workspace")
                .hasMessageContaining("LEGACY_VAR")
                .hasMessageNotContaining("super-secret")
                .extracting(thrown -> ((ExecutionException) thrown).getDiagnostic())
                .isEqualTo(DispatchDiagnostic.VARIABLES);
    }

    @Test
    void shouldNotThrowWhenWorkspaceHasNoVariables() throws ExecutionException {
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.empty());

        HashMap<String, String> terraformVariables = new HashMap<>();
        HashMap<String, String> environmentVariables = new HashMap<>();
        executorService.splitWorkspaceVariablesByCategory(job, terraformVariables, environmentVariables);

        assertThat(terraformVariables).isEmpty();
        assertThat(environmentVariables).isEmpty();
    }

    @Test
    void aJobWithoutAResolvedVersionPassesTheWorkspaceVersionThrough() {
        workspace.setTerraformVersion(">= 1.3.0");

        assertThat(ExecutorService.terraformVersionFor(job)).isEqualTo(">= 1.3.0");
    }

    @Test
    void aJobKeepsItsResolvedVersionEvenIfTheWorkspaceConstraintCouldNowResolveToSomethingNewer() {
        workspace.setTerraformVersion(">= 1.3.0");
        job.setResolvedTerraformVersion("1.16.5");

        // The plan step resolved 1.16.5; whatever the release index now says, the apply step must use it too.
        assertThat(ExecutorService.terraformVersionFor(job)).isEqualTo("1.16.5");
    }

    @Test
    void aNewJobOnTheSameWorkspaceStillResolvesAFreshVersion() {
        workspace.setTerraformVersion(">= 1.3.0");
        job.setResolvedTerraformVersion("1.16.5");
        Job next = new Job();
        next.setId(43);
        next.setWorkspace(workspace);

        assertThat(ExecutorService.terraformVersionFor(next)).isEqualTo(">= 1.3.0");
    }

    @Test
    void aJobRunsItsOwnBranchWithoutTheRefsPrefix() {
        workspace.setBranch("main, develop");

        assertThat(ExecutorService.branchFor(job)).isEqualTo("main");
        job.setOverrideBranch(" ");
        assertThat(ExecutorService.branchFor(job)).isEqualTo("main");
        job.setOverrideBranch("feature/x");
        assertThat(ExecutorService.branchFor(job)).isEqualTo("feature/x");
        job.setOverrideBranch("refs/heads/main");
        assertThat(ExecutorService.branchFor(job)).isEqualTo("main");
        job.setOverrideBranch("refs/tags/v1.0.0");
        assertThat(ExecutorService.branchFor(job)).isEqualTo("v1.0.0");
    }

    @Test
    void aBlankResolvedVersionIsIgnored() {
        workspace.setTerraformVersion("1.5.7");
        job.setResolvedTerraformVersion(" ");

        assertThat(ExecutorService.terraformVersionFor(job)).isEqualTo("1.5.7");
    }

    @Test
    void shouldPersistJobOverrideSourceWhenNotAlreadySet() {
        String resolved = "https://localhost/remote/tfe/v2/configuration-versions/abc/terraformContent.tar.gz";

        executorService.persistJobOverrideSource(job, "remote-content", resolved);

        assertThat(job.getOverrideSource()).isEqualTo(resolved);
        verify(jobRepository).save(job);
    }

    @Test
    void shouldNotPersistJobOverrideSourceWhenAlreadySet() {
        String original = "https://localhost/remote/tfe/v2/configuration-versions/original/terraformContent.tar.gz";
        String resolved = "https://localhost/remote/tfe/v2/configuration-versions/abc/terraformContent.tar.gz";
        job.setOverrideSource(original);

        executorService.persistJobOverrideSource(job, "remote-content", resolved);

        assertThat(job.getOverrideSource()).isEqualTo(original);
        verify(jobRepository, never()).save(job);
    }

    @Test
    void shouldNotPersistJobOverrideSourceForNonRemoteContentBranch() {
        String resolved = "https://github.com/example/repo.git";

        executorService.persistJobOverrideSource(job, "main", resolved);

        assertThat(job.getOverrideSource()).isNull();
        verify(jobRepository, never()).save(job);
    }

    @Test
    void shouldNotPersistJobOverrideSourceWhenResolvedSourceIsBlank() {
        executorService.persistJobOverrideSource(job, "remote-content", "  ");

        assertThat(job.getOverrideSource()).isNull();
        verify(jobRepository, never()).save(job);
    }

    @Test
    void shouldNotPersistJobOverrideSourceWhenResolvedSourceIsEmptyLiteral() {
        executorService.persistJobOverrideSource(job, "remote-content", "empty");

        assertThat(job.getOverrideSource()).isNull();
        verify(jobRepository, never()).save(job);
    }

    @Test
    void shouldNotPersistJobOverrideSourceForVcsWorkspace() {
        // "Run now"'s branch name field is free text - a VCS workspace could arrive here with
        // branch resolved to "remote-content" (e.g. mistyped/pasted), with resolvedSource actually
        // the workspace's git URL via the executorContext.getSource() fallback. Persisting that
        // as job.overrideSource would make the executor try to download a git URL as a tarball.
        workspace.setVcs(new Vcs());
        String gitUrl = "https://github.com/example/repo.git";

        executorService.persistJobOverrideSource(job, "remote-content", gitUrl);

        assertThat(job.getOverrideSource()).isNull();
        verify(jobRepository, never()).save(job);
    }

    @Test
    void shouldNotPersistJobOverrideSourceForSshWorkspace() {
        workspace.setSsh(new Ssh());
        String gitUrl = "git@github.com:example/repo.git";

        executorService.persistJobOverrideSource(job, "remote-content", gitUrl);

        assertThat(job.getOverrideSource()).isNull();
        verify(jobRepository, never()).save(job);
    }

    @Test
    void shouldPersistAppliedConfigurationSourceForRemoteContentApply() {
        workspace.setBranch("remote-content");
        workspace.setSource("empty");
        String applied = "https://localhost/remote/tfe/v2/configuration-versions/abc/terraformContent.tar.gz";

        executorService.persistAppliedConfigurationSource(job, flow(FlowType.terraformApply), applied);

        assertThat(workspace.getSource()).isEqualTo(applied);
        verify(workspaceRepository).updateSource(workspace.getId(), applied);
    }

    @Test
    void shouldNotPersistSourceForSpeculativePlan() {
        workspace.setBranch("remote-content");
        workspace.setSource("empty");
        String planned = "https://localhost/remote/tfe/v2/configuration-versions/abc/terraformContent.tar.gz";

        executorService.persistAppliedConfigurationSource(job, flow(FlowType.terraformPlan), planned);

        assertThat(workspace.getSource()).isEqualTo("empty");
        verify(workspaceRepository, never()).save(workspace);
    }

    @Test
    void shouldNotPersistSourceForVcsWorkspaceOnApply() {
        workspace.setBranch("remote-content");
        workspace.setSource("https://github.com/example/repo.git");
        workspace.setVcs(new Vcs());
        String applied = "https://localhost/remote/tfe/v2/configuration-versions/abc/terraformContent.tar.gz";

        executorService.persistAppliedConfigurationSource(job, flow(FlowType.terraformApply), applied);

        assertThat(workspace.getSource()).isEqualTo("https://github.com/example/repo.git");
        verify(workspaceRepository, never()).save(workspace);
    }

    @Test
    void shouldNotPersistSourceForSshWorkspaceOnApply() {
        workspace.setBranch("remote-content");
        workspace.setSource("git@github.com:example/repo.git");
        workspace.setSsh(new Ssh());
        String applied = "https://localhost/remote/tfe/v2/configuration-versions/abc/terraformContent.tar.gz";

        executorService.persistAppliedConfigurationSource(job, flow(FlowType.terraformApply), applied);

        assertThat(workspace.getSource()).isEqualTo("git@github.com:example/repo.git");
        verify(workspaceRepository, never()).save(workspace);
    }

    @Test
    void shouldNotPersistSourceForNonRemoteContentBranchOnApply() {
        workspace.setBranch("main");
        workspace.setSource("https://github.com/example/repo.git");
        String applied = "https://localhost/remote/tfe/v2/configuration-versions/abc/terraformContent.tar.gz";

        executorService.persistAppliedConfigurationSource(job, flow(FlowType.terraformApply), applied);

        assertThat(workspace.getSource()).isEqualTo("https://github.com/example/repo.git");
        verify(workspaceRepository, never()).save(workspace);
    }

    @Test
    void shouldNotPersistSourceWhenResolvedSourceMatchesCurrentSource() {
        String applied = "https://localhost/remote/tfe/v2/configuration-versions/abc/terraformContent.tar.gz";
        workspace.setBranch("remote-content");
        workspace.setSource(applied);

        executorService.persistAppliedConfigurationSource(job, flow(FlowType.terraformApply), applied);

        assertThat(workspace.getSource()).isEqualTo(applied);
        verify(workspaceRepository, never()).save(workspace);
    }

    @Test
    void shouldNotPersistSourceWhenResolvedSourceIsBlankOnApply() {
        workspace.setBranch("remote-content");
        workspace.setSource("empty");

        executorService.persistAppliedConfigurationSource(job, flow(FlowType.terraformApply), "  ");

        assertThat(workspace.getSource()).isEqualTo("empty");
        verify(workspaceRepository, never()).save(workspace);
    }

    private ExecutorContext createContext() {
        return ExecutorContext.builder()
                .environmentVariables(new HashMap<>())
                .variables(new HashMap<>())
                .build();
    }

    @Test
    void shouldNotSetTfCliArgsWhenAddressListIsEmpty() {
        when(addressRepository.findByJob(job)).thenReturn(List.of());
        ExecutorContext context = createContext();

        ExecutorContext result = executorService.validateJobAddress(context, job);

        assertThat(result.getEnvironmentVariables()).doesNotContainKey("TF_CLI_ARGS_plan");
    }

    @Test
    void shouldSetTfCliArgsPlanForSimpleTargetAddress() {
        Address address = new Address();
        address.setName("aws_s3_bucket.bucket");
        address.setType(AddressType.TARGET);
        when(addressRepository.findByJob(job)).thenReturn(List.of(address));

        ExecutorContext context = createContext();
        ExecutorContext result = executorService.validateJobAddress(context, job);

        assertThat(result.getEnvironmentVariables())
                .containsEntry("TF_CLI_ARGS_plan", " -target=\"aws_s3_bucket.bucket\"");
    }

    @Test
    void shouldEscapeDoubleQuotesInTargetAddressIndexKey() {
        Address address = new Address();
        address.setName("aws_identitystore_user.users[\"name.surname\"]");
        address.setType(AddressType.TARGET);
        when(addressRepository.findByJob(job)).thenReturn(List.of(address));

        ExecutorContext context = createContext();
        ExecutorContext result = executorService.validateJobAddress(context, job);

        assertThat(result.getEnvironmentVariables())
                .containsEntry("TF_CLI_ARGS_plan", " -target=\"aws_identitystore_user.users[\\\"name.surname\\\"]\"");
    }

    @Test
    void shouldEscapeDoubleQuotesInReplaceAddressIndexKey() {
        Address address = new Address();
        address.setName("aws_identitystore_user.users[\"name.surname\"]");
        address.setType(AddressType.REPLACE);
        when(addressRepository.findByJob(job)).thenReturn(List.of(address));

        ExecutorContext context = createContext();
        ExecutorContext result = executorService.validateJobAddress(context, job);

        assertThat(result.getEnvironmentVariables())
                .containsEntry("TF_CLI_ARGS_plan", " -replace=\"aws_identitystore_user.users[\\\"name.surname\\\"]\"");
    }

    @Test
    void shouldHandleMultipleTargetAndReplaceAddressesWithQuotedKeysAndBackslashes() {
        Address target1 = new Address();
        target1.setName("aws_identitystore_user.users[\"name.surname\"]");
        target1.setType(AddressType.TARGET);

        Address target2 = new Address();
        target2.setName("module.user[\"domain\\\\user\"]");
        target2.setType(AddressType.TARGET);

        Address replace = new Address();
        replace.setName("aws_instance.server[\"web-prod\"]");
        replace.setType(AddressType.REPLACE);

        when(addressRepository.findByJob(job)).thenReturn(List.of(target1, target2, replace));

        ExecutorContext context = createContext();
        ExecutorContext result = executorService.validateJobAddress(context, job);

        assertThat(result.getEnvironmentVariables())
                .containsEntry("TF_CLI_ARGS_plan",
                        " -target=\"aws_identitystore_user.users[\\\"name.surname\\\"]\"" +
                        " -target=\"module.user[\\\"domain\\\\\\\\user\\\"]\"" +
                        " -replace=\"aws_instance.server[\\\"web-prod\\\"]\"");
    }

    @Test
    void shouldAppendAddressesToExistingTfCliArgsPlan() {
        Address address = new Address();
        address.setName("aws_s3_bucket.bucket");
        address.setType(AddressType.TARGET);
        when(addressRepository.findByJob(job)).thenReturn(List.of(address));

        ExecutorContext context = createContext();
        context.getEnvironmentVariables().put("TF_CLI_ARGS_plan", "-var-file=variables/dev.tfvars");

        ExecutorContext result = executorService.validateJobAddress(context, job);

        assertThat(result.getEnvironmentVariables())
                .containsEntry("TF_CLI_ARGS_plan", "-var-file=variables/dev.tfvars -target=\"aws_s3_bucket.bucket\"");
    }

    @Test
    void shouldAppendTargetAndReplaceAddressesToExistingTfCliArgsPlan() {
        Address target = new Address();
        target.setName("aws_s3_bucket.bucket");
        target.setType(AddressType.TARGET);

        Address replace = new Address();
        replace.setName("aws_instance.server[\"web-prod\"]");
        replace.setType(AddressType.REPLACE);

        when(addressRepository.findByJob(job)).thenReturn(List.of(target, replace));

        ExecutorContext context = createContext();
        context.getEnvironmentVariables().put("TF_CLI_ARGS_plan", "-var-file=variables/dev.tfvars");

        ExecutorContext result = executorService.validateJobAddress(context, job);

        assertThat(result.getEnvironmentVariables())
                .containsEntry("TF_CLI_ARGS_plan",
                        "-var-file=variables/dev.tfvars" +
                        " -target=\"aws_s3_bucket.bucket\"" +
                        " -replace=\"aws_instance.server[\\\"web-prod\\\"]\"");
    }

    @Test
    void shouldAppendAddressesToEmptyExistingTfCliArgsPlan() {
        Address address = new Address();
        address.setName("aws_s3_bucket.bucket");
        address.setType(AddressType.TARGET);
        when(addressRepository.findByJob(job)).thenReturn(List.of(address));

        ExecutorContext context = createContext();
        context.getEnvironmentVariables().put("TF_CLI_ARGS_plan", "");

        ExecutorContext result = executorService.validateJobAddress(context, job);

        assertThat(result.getEnvironmentVariables())
                .containsEntry("TF_CLI_ARGS_plan", " -target=\"aws_s3_bucket.bucket\"");
    }

    private Job jobWithVcsWorkspace() {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());

        Vcs vcs = new Vcs();
        vcs.setVcsType(VcsType.GITHUB);
        vcs.setConnectionType(VcsConnectionType.STANDALONE);
        vcs.setOrganization(organization);

        Workspace vcsWorkspace = new Workspace();
        vcsWorkspace.setId(UUID.randomUUID());
        vcsWorkspace.setName("my-workspace");
        vcsWorkspace.setBranch("main");
        vcsWorkspace.setOrganization(organization);
        vcsWorkspace.setVcs(vcs);
        vcsWorkspace.setSource("https://github.com/example/repo.git");

        Job vcsJob = new Job();
        vcsJob.setId(42);
        vcsJob.setOrganization(organization);
        vcsJob.setWorkspace(vcsWorkspace);
        return vcsJob;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsUntrustedGitSourcesBeforeAcquiringCredentials(boolean override) {
        Job job = jobWithVcsWorkspace();
        if (override) {
            job.setOverrideSource("https://github.com:8443/example/repo.git");
        } else {
            job.getWorkspace().setSource("https://other.example.org/example/repo.git");
        }
        var error = org.junit.jupiter.api.Assertions.assertThrows(ExecutionException.class,
                () -> executorService.execute(job, "step", flow(FlowType.terraformPlan)));
        assertThat(error.getMessage()).contains("VCS connection origin");
        org.mockito.Mockito.verifyNoInteractions(tokenService);
    }

    @Test
    void cliUploadOnVcsWorkspaceDoesNotRequestGitCredentials() throws Exception {
        dispatchableJob();
        workspace.setVcs(jobWithVcsWorkspace().getWorkspace().getVcs());
        workspace.getVcs().setOrganization(workspace.getOrganization());
        job.setOverrideBranch("remote-content");
        job.setOverrideSource("https://localhost/remote/tfe/v2/configuration-versions/" + UUID.randomUUID()
                + "/terraformContent.tar.gz");
        executorService.publicUrls = new PublicUrls("", "localhost", "", "");
        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));
        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), captor.capture());
        assertThat(captor.getValue().getAccessToken()).isNull();
        org.mockito.Mockito.verifyNoInteractions(tokenService);
    }

    private void configureSshWorkspace(boolean withVcs) {
        dispatchableJob();
        Ssh ssh = new Ssh();
        ssh.setOrganization(workspace.getOrganization());
        ssh.setSshType(SshType.ed25519);
        ssh.setPrivateKey("checkout-key");
        workspace.setSsh(ssh);
        workspace.setSource("git@github.com:example/repo.git");
        if (withVcs) {
            workspace.setVcs(jobWithVcsWorkspace().getWorkspace().getVcs());
            workspace.getVcs().setOrganization(workspace.getOrganization());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void policyEvaluationDoesNotDispatchWorkspaceOrModuleKeys(boolean withVcs) throws Exception {
        configureSshWorkspace(withVcs);
        workspace.setModuleSshKey(UUID.randomUUID().toString());

        executorService.execute(job, "policy", flow(FlowType.policyEvaluation));

        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), captor.capture());
        assertThat(captor.getValue().getAccessToken()).isNull();
        assertThat(captor.getValue().getVcsType()).isEqualTo("PUBLIC");
        assertThat(captor.getValue().getModuleSshKey()).isNull();
        org.mockito.Mockito.verifyNoInteractions(tokenService, sshRepository);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void remoteContentOnlyUsesTheExplicitModuleKeyForInit(boolean withVcs) throws Exception {
        configureSshWorkspace(withVcs);
        job.setOverrideBranch("remote-content");
        job.setOverrideSource("https://localhost/remote/tfe/v2/configuration-versions/" + UUID.randomUUID()
                + "/terraformContent.tar.gz");
        Ssh moduleKey = new Ssh();
        moduleKey.setId(UUID.randomUUID());
        moduleKey.setOrganization(workspace.getOrganization());
        moduleKey.setPrivateKey("module-key");
        workspace.setModuleSshKey(moduleKey.getId().toString());
        when(sshRepository.findById(moduleKey.getId())).thenReturn(Optional.of(moduleKey));

        executorService.execute(job, "plan", flow(FlowType.terraformPlan));

        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), captor.capture());
        assertThat(captor.getValue().getAccessToken()).isNull();
        assertThat(captor.getValue().getVcsType()).isEqualTo("PUBLIC");
        assertThat(captor.getValue().getModuleSshKey()).isEqualTo("module-key");
        org.mockito.Mockito.verifyNoInteractions(tokenService);
    }

    @Test
    void gitCheckoutStillDispatchesTheWorkspaceSshKey() throws Exception {
        configureSshWorkspace(false);
        executorService.execute(job, "plan", flow(FlowType.terraformPlan));
        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), captor.capture());
        assertThat(captor.getValue().getVcsType()).isEqualTo("SSH~id_ed25519");
        assertThat(captor.getValue().getAccessToken()).isEqualTo("checkout-key");
        org.mockito.Mockito.verifyNoInteractions(tokenService);
    }

    // Issue #3665: a terminal VcsTokenAcquisitionException (e.g. the GitHub App is not
    // installed) must stop dispatch with a plain terminal ExecutionException, not escape
    // unchecked or be swallowed.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void classifiesUnavailableWorkspaceOAuth(boolean reconnect) throws Exception {
        Job vcsJob = jobWithVcsWorkspace();
        when(tokenService.getReadOnlyRepositoryAccessToken(vcsJob.getWorkspace().getSource(), vcsJob.getWorkspace().getVcs()))
                .thenThrow(new OAuthUnavailableException(reconnect));
        var error = org.junit.jupiter.api.Assertions.assertThrows(ExecutionException.class,
                () -> executorService.execute(vcsJob, "step", flow(FlowType.terraformPlan)));
        assertThat(error instanceof DispatchRetryableException).isEqualTo(!reconnect);
        assertThat(error.getDiagnostic()).isEqualTo(DispatchDiagnostic.VCS_TOKEN);
    }

    @Test
    void shouldRethrowTerminalVcsTokenFailureAsExecutionException() throws Exception {
        Job vcsJob = jobWithVcsWorkspace();
        when(tokenService.getReadOnlyRepositoryAccessToken(vcsJob.getWorkspace().getSource(), vcsJob.getWorkspace().getVcs()))
                .thenThrow(new VcsTokenAcquisitionException("GitHub App cannot access 'example/repo' (404).", null, false));

        assertThatThrownBy(() -> executorService.execute(vcsJob, "step-1", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .isNotInstanceOf(DispatchRetryableException.class)
                .hasMessageContaining("GitHub App cannot access")
                .extracting(thrown -> ((ExecutionException) thrown).getDiagnostic())
                .isEqualTo(DispatchDiagnostic.VCS_TOKEN);
    }

    // Issue #3665/#3666: a retryable VcsTokenAcquisitionException (e.g. a GitHub rate limit)
    // must surface as DispatchRetryableException, carrying the provider's retry-after hint, so
    // ScheduleJob's bounded dispatch-retry budget (not an instant failure) handles it.
    @Test
    void shouldRethrowRetryableVcsTokenFailureAsDispatchRetryableExceptionWithHint() throws Exception {
        Job vcsJob = jobWithVcsWorkspace();
        Duration retryAfter = Duration.ofSeconds(30);
        when(tokenService.getReadOnlyRepositoryAccessToken(vcsJob.getWorkspace().getSource(), vcsJob.getWorkspace().getVcs()))
                .thenThrow(new VcsTokenAcquisitionException("GitHub rate-limited this request (429). Will retry.",
                        null, true, retryAfter));

        assertThatThrownBy(() -> executorService.execute(vcsJob, "step-1", flow(FlowType.terraformPlan)))
                .isInstanceOf(DispatchRetryableException.class)
                .extracting(thrown -> ((DispatchRetryableException) thrown).getRetryAfter())
                .isEqualTo(retryAfter);
    }
    @Test
    void jobVariablesOverrideWorkspaceInputsAndReachPlanAndSavedApplyWithoutMutation() throws Exception {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("test");
        job.setOrganization(organization);
        workspace.setId(UUID.randomUUID());
        workspace.setOrganization(organization);
        workspace.setBranch("main");
        workspace.setSource("https://github.com/example/repo.git");
        workspace.setTerraformVersion("1.14.0");
        workspace.setIacType("terraform");
        Variable old = new Variable();
        old.setKey("key");
        old.setValue("workspace-default");
        old.setCategory(Category.TERRAFORM);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(old)));
        job.setEncryptedVariables(jobVariablesService.encrypt(
                Map.of("key", "private-key-first\nprivate-key-second\n", "empty", "")));
        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));
        job.setTerraformPlan("saved-plan");
        Flow apply = flow(FlowType.terraformApply);
        apply.setRequireSavedPlan(true);
        executorService.execute(job, "apply-step", apply);
        var contexts = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService, org.mockito.Mockito.times(2)).send(org.mockito.ArgumentMatchers.eq(job), contexts.capture());
        for (ExecutorContext context : contexts.getAllValues()) {
            assertThat(context.getEnvironmentVariables()).containsEntry("TF_VAR_key", "private-key-first\nprivate-key-second\n");
            assertThat(context.getEnvironmentVariables()).containsEntry("TF_VAR_empty", "");
            assertThat(context.getVariables()).doesNotContainKey("key");
            assertThat(context.toString()).doesNotContain("private-key");
        }
        assertThat(contexts.getValue().isRequireSavedPlan()).isTrue();
        assertThat(old.getValue()).isEqualTo("workspace-default");
        verify(variableRepository, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void cliRunVariablesReplaceWorkspaceInputsAsArgumentsForPlanAndSavedApply() throws Exception {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("test");
        job.setOrganization(organization);
        workspace.setId(UUID.randomUUID());
        workspace.setOrganization(organization);
        workspace.setBranch("main");
        workspace.setSource("https://github.com/example/repo.git");
        workspace.setTerraformVersion("1.14.0");
        workspace.setIacType("terraform");
        Variable old = new Variable();
        old.setKey("example");
        old.setValue("workspace-default");
        old.setCategory(Category.TERRAFORM);
        Variable untouched = new Variable();
        untouched.setKey("untouched");
        untouched.setValue("workspace-value");
        untouched.setCategory(Category.TERRAFORM);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(old, untouched)));
        job.setEncryptedVariables(jobVariablesService.encrypt(Map.of("example", "\"private-from-cli\"", "names", "[\"a\", \"b\"]")));
        job.setVariablesAsArguments(true);
        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));
        job.setTerraformPlan("saved-plan");
        Flow apply = flow(FlowType.terraformApply);
        apply.setRequireSavedPlan(true);
        executorService.execute(job, "apply-step", apply);
        var contexts = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService, org.mockito.Mockito.times(2)).send(org.mockito.ArgumentMatchers.eq(job), contexts.capture());
        for (ExecutorContext context : contexts.getAllValues()) {
            assertThat(context.getVariables()).containsEntry("example", "private-from-cli")
                    .containsEntry("names", "[\"a\", \"b\"]").containsEntry("untouched", "workspace-value");
            assertThat(context.getEnvironmentVariables()).doesNotContainKeys("TF_VAR_example", "TF_VAR_names");
            // Only the literal that is not a string also goes to the variable file of a newer executor.
            assertThat(context.getHclVariables()).containsOnly(Map.entry("names", "[\"a\", \"b\"]"));
            assertThat(context.toString()).doesNotContain("private-from-cli");
        }
        assertThat(old.getValue()).isEqualTo("workspace-default");
        verify(variableRepository, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void unreadableJobVariablesFailTheDispatchWithoutLeakingCiphertext() {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("test");
        job.setOrganization(organization);
        workspace.setId(UUID.randomUUID());
        workspace.setOrganization(organization);
        workspace.setBranch("main");
        workspace.setSource("https://github.com/example/repo.git");
        workspace.setTerraformVersion("1.14.0");
        workspace.setIacType("terraform");
        job.setEncryptedVariables("private-invalid-ciphertext");
        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .hasMessageNotContaining("private-invalid-ciphertext");
    }

    private void dispatchableJob() {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("test");
        job.setOrganization(organization);
        workspace.setId(UUID.randomUUID());
        workspace.setOrganization(organization);
        workspace.setBranch("main");
        workspace.setSource("https://github.com/example/repo.git");
        workspace.setTerraformVersion("1.14.0");
        workspace.setIacType("terraform");
    }

    @Test
    void inheritedAgentUsesPersistentExecutorWhenEphemeralIsEnabled() throws Exception {
        dispatchableJob();
        workspace.setInheritAgent(true);
        workspace.getOrganization().setDefaultAgent(new Agent());
        Variable enable = new Variable();
        enable.setKey("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR");
        enable.setValue("1");
        enable.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enable)));

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));

        verify(persistentExecutorService).send(eq(job), any());
        verify(ephemeralExecutorService, never()).send(any(), any());
    }

    @Test
    void noSelectedAgentKeepsEphemeralDispatch() throws Exception {
        dispatchableJob();
        Variable enable = new Variable();
        enable.setKey("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR");
        enable.setValue("1");
        enable.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enable)));

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));

        verify(ephemeralExecutorService).send(eq(job), any());
        verify(persistentExecutorService, never()).send(any(), any());
    }

    private Variable ephemeralFlag(Category category, String value) {
        Variable enable = new Variable();
        enable.setKey("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR");
        enable.setValue(value);
        enable.setCategory(category);
        return enable;
    }

    private void workspaceFlag(String value) {
        when(variableRepository.findFirstByWorkspaceAndCategoryAndKey(workspace, Category.ENV,
                "TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR")).thenReturn(Optional.of(ephemeralFlag(Category.ENV, value)));
    }

    private void organizationFlag(String key, String value) {
        io.terrakube.api.rs.globalvar.Globalvar global = new io.terrakube.api.rs.globalvar.Globalvar();
        global.setKey(key);
        global.setValue(value);
        global.setCategory(Category.ENV);
        when(globalVarRepository.getGlobalvarByOrganizationAndCategoryAndKey(job.getOrganization(), Category.ENV, key))
                .thenReturn(global);
    }

    private io.terrakube.api.rs.collection.Collection collectionWithFlag(String value) {
        io.terrakube.api.rs.collection.item.Item item = new io.terrakube.api.rs.collection.item.Item();
        item.setKey("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR");
        item.setValue(value);
        item.setCategory(Category.ENV);
        io.terrakube.api.rs.collection.Collection collection = new io.terrakube.api.rs.collection.Collection();
        collection.setItem(List.of(item));
        return collection;
    }

    @Test
    void bothCategoriesUseOneSetOfDefaultsPerDispatch() throws Exception {
        dispatchableJob();
        var collection = collectionWithFlag("0");
        var region = new Item();
        region.setKey("region");
        region.setCategory(Category.TERRAFORM);
        region.setValue("west");
        collection.setItem(List.of(collection.getItem().getFirst(), region));
        when(collectionResolutionService.resolve(workspace, job.getOrganization())).thenReturn(List.of(collection));

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));

        var sent = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), sent.capture());
        assertThat(sent.getValue().getEnvironmentVariables())
                .containsEntry("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR", "0").doesNotContainKey("region");
        assertThat(sent.getValue().getVariables()).containsOnly(Map.entry("region", "west"));
        verify(collectionResolutionService).resolve(workspace, job.getOrganization());
        verify(globalVarRepository).findByOrganization(job.getOrganization());
    }

    @Test
    void declaredInputsInBothCategoriesSkipDefaultsEvenWhenOneMappingIsEmpty() throws Exception {
        dispatchableJob();
        organizationFlag("EPHEMERAL", "1");
        var imported = new ImportCommands();
        imported.setInputsEnv(Map.of("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR", "$EPHEMERAL"));
        Flow flow = flow(FlowType.terraformPlan);
        flow.setImportCommands(imported);
        flow.setInputsTerraform(Map.of());

        executorService.execute(job, "plan-step", flow);

        verify(ephemeralExecutorService).send(eq(job), any());
        verify(collectionResolutionService, never()).resolve(any(), any());
        verify(globalVarRepository, never()).findByOrganization(any());
    }

    @Test
    void credentialFailureBeforeTerraformInputsDoesNotReadUnusedDefaults() throws Exception {
        dispatchableJob();
        organizationFlag("USE_AWS", "true");
        Flow flow = flow(FlowType.terraformPlan);
        flow.setInputsEnv(Map.of("ENABLE_DYNAMIC_CREDENTIALS_AWS", "$USE_AWS"));
        when(dynamicCredentialsService.generateDynamicCredentialsAws(eq(job), any(), isNull()))
                .thenThrow(new DynamicCredentialsException("Temporarily unavailable", null, true));

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow))
                .isInstanceOf(DispatchRetryableException.class);

        verify(collectionResolutionService, never()).resolve(any(), any());
        verify(globalVarRepository, never()).findByOrganization(any());
        verify(persistentExecutorService, never()).send(any(), any());
        verify(ephemeralExecutorService, never()).send(any(), any());
    }

    @Test
    void aRejectedDispatchReadsCurrentDefaultsWhenTheSameStepIsRetried() throws Exception {
        dispatchableJob();
        when(collectionResolutionService.resolve(workspace, job.getOrganization()))
                .thenReturn(List.of(collectionWithFlag("0")))
                .thenReturn(List.of(collectionWithFlag("1")));
        org.mockito.Mockito.doThrow(new ExecutorUnavailableException("busy"))
                .when(persistentExecutorService).send(eq(job), any());
        Flow flow = flow(FlowType.terraformPlan);

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow))
                .isInstanceOf(ExecutorUnavailableException.class);
        executorService.execute(job, "plan-step", flow);

        verify(ephemeralExecutorService).send(eq(job), any());
        verify(globalVarRepository, times(2)).findByOrganization(job.getOrganization());
        verify(collectionResolutionService, times(2)).resolve(workspace, job.getOrganization());
    }

    @Test
    void aWorkspaceVariableMakesTheJobAnEphemeralCandidate() {
        dispatchableJob();
        workspaceFlag("1");

        assertThat(executorService.isEphemeralCandidate(job, flow(FlowType.terraformPlan))).isTrue();
    }

    @Test
    void anOrganizationGlobalVariableMakesTheJobAnEphemeralCandidate() {
        dispatchableJob();
        organizationFlag("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR", "1");

        assertThat(executorService.isEphemeralCandidate(job, flow(FlowType.terraformPlan))).isTrue();
        verify(variableRepository, never()).findByWorkspace(any());
        verify(globalVarRepository, never()).findByOrganization(any());
    }

    @Test
    void aWorkspaceVariableSetToZeroWinsOverAnEnabledGlobalVariable() {
        dispatchableJob();
        workspaceFlag("0");

        assertThat(executorService.isEphemeralCandidate(job, flow(FlowType.terraformPlan))).isFalse();
        verify(globalVarRepository, never()).getGlobalvarByOrganizationAndCategoryAndKey(any(), any(), any());
    }

    @Test
    void aCollectionItemMakesTheJobAnEphemeralCandidate() {
        dispatchableJob();
        when(collectionResolutionService.resolve(any(), any())).thenReturn(List.of(collectionWithFlag("1")));

        assertThat(executorService.isEphemeralCandidate(job, flow(FlowType.terraformPlan))).isTrue();
    }

    @Test
    void anOrganizationGlobalVariableSetToZeroWinsOverAnEnabledCollection() {
        dispatchableJob();
        organizationFlag("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR", "0");

        assertThat(executorService.isEphemeralCandidate(job, flow(FlowType.terraformPlan))).isFalse();
        verify(collectionResolutionService, never()).resolve(any(), any());
    }

    @Test
    void aJobWithoutTheFlagIsNotAnEphemeralCandidate() {
        dispatchableJob();
        when(collectionResolutionService.resolve(any(), any())).thenReturn(List.of());

        assertThat(executorService.isEphemeralCandidate(job, flow(FlowType.terraformPlan))).isFalse();
    }

    @Test
    void aTemplateWithInputsEnvIgnoresTheOrganizationDefaultsAndCollections() {
        dispatchableJob();
        Flow flow = flow(FlowType.terraformPlan);
        flow.setInputsEnv(Map.of("SOME_OTHER_VARIABLE", "$SOME_GLOBAL"));

        assertThat(executorService.isEphemeralCandidate(job, flow)).isFalse();
        verify(collectionResolutionService, never()).resolve(any(), any());
        verify(globalVarRepository, never()).getGlobalvarByOrganizationAndCategoryAndKey(any(), any(),
                eq("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR"));
    }

    @Test
    void aTemplateThatMapsTheFlagFromAGlobalVariableIsAnEphemeralCandidate() {
        dispatchableJob();
        organizationFlag("EPHEMERAL", "1");
        Flow flow = flow(FlowType.terraformPlan);
        flow.setInputsEnv(Map.of("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR", "$EPHEMERAL"));

        assertThat(executorService.isEphemeralCandidate(job, flow)).isTrue();
    }

    @Test
    void aTemplateThatImportsTheFlagIsAnEphemeralCandidate() {
        dispatchableJob();
        organizationFlag("EPHEMERAL", "1");
        io.terrakube.api.plugin.scheduler.job.tcl.model.ImportCommands imported =
                new io.terrakube.api.plugin.scheduler.job.tcl.model.ImportCommands();
        imported.setInputsEnv(Map.of("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR", "$EPHEMERAL"));
        Flow flow = flow(FlowType.terraformPlan);
        flow.setImportCommands(imported);

        assertThat(executorService.isEphemeralCandidate(job, flow)).isTrue();
    }

    @Test
    void aWorkspaceVariableStillWinsOverTheInputsOfATemplate() {
        dispatchableJob();
        workspaceFlag("0");
        Flow flow = flow(FlowType.terraformPlan);
        flow.setInputsEnv(Map.of("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR", "$EPHEMERAL"));

        assertThat(executorService.isEphemeralCandidate(job, flow)).isFalse();
    }

    @Test
    void aSelectedAgentIsNeverAnEphemeralCandidate() {
        dispatchableJob();
        workspace.setInheritAgent(true);
        workspace.getOrganization().setDefaultAgent(new Agent());

        assertThat(executorService.isEphemeralCandidate(job, flow(FlowType.terraformPlan))).isFalse();
        verify(variableRepository, never()).findFirstByWorkspaceAndCategoryAndKey(any(), any(), any());
    }

    @Test
    void anEphemeralStepIsSentWithoutAskingForAPoolSlot() throws Exception {
        dispatchableJob();
        when(variableRepository.findByWorkspace(workspace))
                .thenReturn(Optional.of(List.of(ephemeralFlag(Category.ENV, "1"))));

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan), () -> {
            throw new AssertionError("an ephemeral step must not wait for the shared executor pool");
        });

        verify(ephemeralExecutorService).send(eq(job), any());
        verify(persistentExecutorService, never()).send(any(), any());
    }

    @Test
    void aStepThatNeedsThePoolStaysQueuedWhileAnOlderJobIsWaitingForIt() throws Exception {
        dispatchableJob();

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan), () -> false))
                .isInstanceOf(DispatchNotClaimedException.class)
                .hasMessageContaining("older job is waiting");

        verify(persistentExecutorService, never()).send(any(), any());
        verify(ephemeralExecutorService, never()).send(any(), any());
    }

    @Test
    void aStepThatNeedsThePoolIsSentOnceItIsTheOldestOneWaiting() throws Exception {
        dispatchableJob();

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan), () -> true);

        verify(persistentExecutorService).send(eq(job), any());
    }

    @org.junit.jupiter.api.AfterEach
    void clearLease() {
        io.terrakube.api.plugin.scheduler.ExecutionLeaseContext.clear();
    }

    @Test
    void aFailedVaultLoginStopsTheDispatchBeforeAnythingIsSubmitted() throws Exception {
        dispatchableJob();
        Variable enable = new Variable();
        enable.setKey("ENABLE_DYNAMIC_CREDENTIALS_VAULT");
        enable.setValue("true");
        enable.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enable)));
        when(dynamicCredentialsService.generateDynamicCredentialsVault(eq(job), any(), isNull()))
                .thenThrow(new io.terrakube.api.plugin.token.dynamic.DynamicCredentialsException(
                        "Vault dynamic credentials: Vault rejected the login with HTTP 403"));

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("Vault rejected the login with HTTP 403");

        verify(persistentExecutorService, never()).send(any(), any());
    }

    @Test
    void aFailedVaultLoginDuringPlanPhaseStopsTheDispatch() throws Exception {
        dispatchableJob();
        Variable enable = new Variable();
        enable.setKey("ENABLE_DYNAMIC_CREDENTIALS_VAULT");
        enable.setValue("true");
        enable.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enable)));
        when(dynamicCredentialsService.runPhase(eq(job), any())).thenReturn("plan");
        when(dynamicCredentialsService.generateDynamicCredentialsVault(eq(job), any(), eq("plan")))
                .thenThrow(new io.terrakube.api.plugin.token.dynamic.DynamicCredentialsException(
                        "Vault dynamic credentials: Vault rejected the login with HTTP 403"));

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("Vault rejected the login with HTTP 403");

        verify(persistentExecutorService, never()).send(any(), any());
    }

    @Test
    void aTaggedVaultFlagAloneSetsTheRunPhaseAndLogsIn() throws Exception {
        dispatchableJob();
        Variable enable = new Variable();
        enable.setKey("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED");
        enable.setValue("true");
        enable.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enable)));
        when(dynamicCredentialsService.runPhase(eq(job), any())).thenReturn("plan");
        when(dynamicCredentialsService.generateDynamicCredentialsVault(eq(job), any(), eq("plan")))
                .thenAnswer(inv -> {
                    HashMap<String, String> env = new HashMap<>(inv.<HashMap<String, String>>getArgument(1));
                    env.put("VAULT_TOKEN_SHARED", "shared-token");
                    return env;
                });

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));

        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService, times(1)).send(eq(job), captor.capture());
        verify(dynamicCredentialsService).runPhase(eq(job), any());
        verify(dynamicCredentialsService).generateDynamicCredentialsVault(eq(job), any(), eq("plan"));
        assertThat(captor.getValue().getEnvironmentVariables())
                .containsEntry("TERRAKUBE_RUN_PHASE", "plan")
                .containsEntry("VAULT_TOKEN_SHARED", "shared-token");
    }

    @Test
    void theDefaultAndTaggedVaultFlagsLogInWithOneCall() throws Exception {
        dispatchableJob();
        Variable enableDefault = new Variable();
        enableDefault.setKey("ENABLE_DYNAMIC_CREDENTIALS_VAULT");
        enableDefault.setValue("true");
        enableDefault.setCategory(Category.ENV);
        Variable enableTagged = new Variable();
        enableTagged.setKey("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED");
        enableTagged.setValue("true");
        enableTagged.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enableDefault, enableTagged)));
        when(dynamicCredentialsService.generateDynamicCredentialsVault(eq(job), any(), isNull()))
                .thenAnswer(inv -> new HashMap<>(inv.<HashMap<String, String>>getArgument(1)));

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));

        verify(dynamicCredentialsService, times(1)).generateDynamicCredentialsVault(eq(job), any(), any());
        verify(persistentExecutorService, times(1)).send(eq(job), any());
    }

    @Test
    void aFailedTaggedVaultLoginStopsTheDispatchBeforeAnythingIsSubmitted() throws Exception {
        dispatchableJob();
        Variable enable = new Variable();
        enable.setKey("ENABLE_DYNAMIC_CREDENTIALS_VAULT_SHARED");
        enable.setValue("true");
        enable.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enable)));
        when(dynamicCredentialsService.generateDynamicCredentialsVault(eq(job), any(), isNull()))
                .thenThrow(new io.terrakube.api.plugin.token.dynamic.DynamicCredentialsException(
                        "Vault dynamic credentials [SHARED]: VAULT_ADDR_SHARED is not set"));

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("[SHARED]: VAULT_ADDR_SHARED is not set");

        verify(persistentExecutorService, never()).send(any(), any());
    }

    // GHSA-46v9-49r4-cgrj: a workspace whose name makes the token subject ambiguous gets no AWS, Azure or GCP token
    // either, and the job stops before anything is submitted.
    @Test
    void refusedAwsCredentialsStopTheDispatchBeforeAnythingIsSubmitted() throws Exception {
        dispatchableJob();
        Variable enable = new Variable();
        enable.setKey("ENABLE_DYNAMIC_CREDENTIALS_AWS");
        enable.setValue("true");
        enable.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enable)));
        when(dynamicCredentialsService.generateDynamicCredentialsAws(eq(job), any(), isNull()))
                .thenThrow(new io.terrakube.api.plugin.token.dynamic.DynamicCredentialsException(
                        "Dynamic credentials: the workspace name 'prod:run_phase:apply' contains ':'"));

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("contains ':'");

        verify(persistentExecutorService, never()).send(any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"false", " FALSE "})
    void disabledDynamicCredentialFlagsDoNotIssueTokensOrSetRunPhase(String value) throws Exception {
        dispatchableJob();
        var flags = new java.util.ArrayList<Variable>();
        for (String provider : List.of("AWS", "AZURE", "GCP", "VAULT")) {
            Variable flag = new Variable();
            flag.setKey("ENABLE_DYNAMIC_CREDENTIALS_" + provider);
            flag.setValue(value);
            flag.setCategory(Category.ENV);
            flags.add(flag);
        }
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(flags));
        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));
        org.mockito.Mockito.verifyNoInteractions(dynamicCredentialsService);
        ArgumentCaptor<ExecutorContext> context = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), context.capture());
        assertThat(context.getValue().getEnvironmentVariables())
                .doesNotContainKeys("TERRAKUBE_RUN_PHASE", "TF_VAR_terrakube_run_phase");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("legacyCredentialFlags")
    void legacyFlagsCannotDispatchWithoutTheRequestedCredentials(String provider, String value) throws Exception {
        dispatchableJob();
        Variable flag = new Variable();
        flag.setKey("ENABLE_DYNAMIC_CREDENTIALS_" + provider);
        flag.setValue(value);
        flag.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(flag)));
        var failure = new io.terrakube.api.plugin.token.dynamic.DynamicCredentialsException("signing unavailable");
        switch (provider) {
            case "AWS" -> when(dynamicCredentialsService.generateDynamicCredentialsAws(eq(job), any(), isNull())).thenThrow(failure);
            case "GCP" -> when(dynamicCredentialsService.generateDynamicCredentialsGcp(eq(job), any(), isNull())).thenThrow(failure);
            case "AZURE" -> when(dynamicCredentialsService.generateDynamicCredentialsAzure(eq(job), any(), isNull())).thenThrow(failure);
            case "VAULT" -> when(dynamicCredentialsService.generateDynamicCredentialsVault(eq(job), any(), isNull())).thenThrow(failure);
        }
        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isExactlyInstanceOf(ExecutionException.class).hasCause(failure);
        verify(persistentExecutorService, never()).send(any(), any());
        verify(ephemeralExecutorService, never()).send(any(), any());
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> legacyCredentialFlags() {
        return List.of("AWS", "GCP", "AZURE", "VAULT").stream().flatMap(provider ->
                List.of("1", "", "yes", "0").stream().map(value ->
                        org.junit.jupiter.params.provider.Arguments.of(provider, value)));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void onlyTransientCredentialFailuresEnterDispatchRetry(boolean retryable) throws Exception {
        dispatchableJob();
        Variable flag = new Variable();
        flag.setKey("ENABLE_DYNAMIC_CREDENTIALS_AWS");
        flag.setValue(" TRUE ");
        flag.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(flag)));
        var failure = new io.terrakube.api.plugin.token.dynamic.DynamicCredentialsException(
                "AWS KMS could not sign the workload identity JWT", null, retryable);
        when(dynamicCredentialsService.generateDynamicCredentialsAws(eq(job), any(), isNull())).thenThrow(failure);

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isExactlyInstanceOf(retryable ? DispatchRetryableException.class : ExecutionException.class)
                .hasCause(failure);
        verify(persistentExecutorService, never()).send(any(), any());
        verify(ephemeralExecutorService, never()).send(any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void taggedDispatchRespectsNativeFlagAndOverwritesStaleRunPhase(boolean nativeEnabled) throws Exception {
        dispatchableJob();
        Variable enableAws = new Variable();
        enableAws.setKey("TFC_AWS_PROVIDER_AUTH_central_dev");
        enableAws.setValue("true");
        enableAws.setCategory(Category.ENV);
        Variable staleEnv = new Variable();
        staleEnv.setKey("TERRAKUBE_RUN_PHASE");
        staleEnv.setValue("apply");
        staleEnv.setCategory(Category.ENV);
        Variable staleTfVar = new Variable();
        staleTfVar.setKey("TF_VAR_terrakube_run_phase");
        staleTfVar.setValue("apply");
        staleTfVar.setCategory(Category.ENV);
        Variable nativeFlag = new Variable();
        nativeFlag.setKey("ENABLE_DYNAMIC_CREDENTIALS_AWS");
        nativeFlag.setValue(Boolean.toString(nativeEnabled));
        nativeFlag.setCategory(Category.ENV);
        Variable role = new Variable();
        role.setKey("AWS_ROLE_ARN");
        role.setValue("workspace-role");
        role.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enableAws, staleEnv, staleTfVar, nativeFlag, role)));
        when(dynamicCredentialsService.runPhase(eq(job), any())).thenReturn("plan");
        var identities = new java.util.HashMap<String, io.terrakube.common.credentials.AwsWebIdentity>();
        identities.put("central_dev", new io.terrakube.common.credentials.AwsWebIdentity("alias-role", "token"));
        if (nativeEnabled) {
            identities.put("", new io.terrakube.common.credentials.AwsWebIdentity("native-role", "token"));
        }
        when(dynamicCredentialsService.generateTfcAwsCredentials(eq(job), any(), eq(Set.of("central_dev")), eq("plan")))
                .thenReturn(identities);

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));

        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService, times(1)).send(eq(job), captor.capture());
        assertThat(captor.getValue().getAwsProviderIdentities()).isEqualTo(identities);
        var env = captor.getValue().getEnvironmentVariables();
        if (nativeEnabled) {
            assertThat(env).doesNotContainKeys("ENABLE_DYNAMIC_CREDENTIALS_AWS", "AWS_ROLE_ARN", "AWS_WEB_IDENTITY_TOKEN_FILE");
        } else {
            assertThat(env).containsEntry("AWS_ROLE_ARN", "workspace-role");
        }
        assertThat(env)
                .containsEntry("TERRAKUBE_RUN_PHASE", "plan")
                .containsEntry("TF_VAR_terrakube_run_phase", "plan");
    }

    @Test
    void taggedAudienceAloneEnablesWorkloadIdentityForTheStep() throws Exception {
        dispatchableJob();
        Variable audience = new Variable();
        audience.setKey("TERRAKUBE_WORKLOAD_IDENTITY_AUDIENCE_EXAMPLE");
        audience.setValue("https://example.org");
        audience.setCategory(Category.ENV);
        Variable stale = new Variable();
        stale.setKey("TERRAKUBE_WORKLOAD_IDENTITY_TOKEN_EXAMPLE");
        stale.setValue("stale");
        stale.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(audience, stale)));
        when(dynamicCredentialsService.runPhase(eq(job), any())).thenReturn("plan");

        when(dynamicCredentialsService.generateWorkloadIdentityTokens(eq(job), any(), eq("plan")))
                .thenReturn(Map.of("TERRAKUBE_WORKLOAD_IDENTITY_TOKEN_EXAMPLE", "signed"));
        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));

        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), captor.capture());
        assertThat(captor.getValue().getEnvironmentVariables())
                .containsEntry("TERRAKUBE_RUN_PHASE", "plan")
                .containsEntry("TERRAKUBE_WORKLOAD_IDENTITY_TOKEN_EXAMPLE", "signed");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", "  ", " FALSE "})
    void workspaceCanDisableInheritedWorkloadAudience(String value) throws Exception {
        dispatchableJob();
        var global = new io.terrakube.api.rs.globalvar.Globalvar();
        global.setKey("TERRAKUBE_WORKLOAD_IDENTITY_AUDIENCE_EXAMPLE");
        global.setCategory(Category.ENV);
        global.setValue("inherited");
        when(globalVarRepository.findByOrganization(job.getOrganization())).thenReturn(List.of(global));
        Variable override = new Variable();
        override.setKey(global.getKey());
        override.setCategory(Category.ENV);
        override.setValue(value);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(override)));

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));

        org.mockito.Mockito.verifyNoInteractions(dynamicCredentialsService);
        verify(persistentExecutorService).send(eq(job), any());
    }

    @Test
    void workloadIdentityFailureStopsDispatch() throws Exception {
        dispatchableJob();
        Variable audience = new Variable();
        audience.setKey("TERRAKUBE_WORKLOAD_IDENTITY_AUDIENCE");
        audience.setValue("example");
        audience.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(audience)));
        var failure = new io.terrakube.api.plugin.token.dynamic.DynamicCredentialsException("signing unavailable");
        when(dynamicCredentialsService.generateWorkloadIdentityTokens(eq(job), any(), isNull())).thenThrow(failure);

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isExactlyInstanceOf(ExecutionException.class).hasCause(failure);
        verify(persistentExecutorService, never()).send(any(), any());
        verify(ephemeralExecutorService, never()).send(any(), any());
    }

    @Test
    void applyStepSetsRunPhaseVariables() throws Exception {
        dispatchableJob();
        Variable enableAws = new Variable();
        enableAws.setKey("ENABLE_DYNAMIC_CREDENTIALS_AWS");
        enableAws.setValue("true");
        enableAws.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enableAws)));
        when(dynamicCredentialsService.runPhase(eq(job), any())).thenReturn("apply");
        when(dynamicCredentialsService.generateDynamicCredentialsAws(eq(job), any(), eq("apply")))
                .thenAnswer(inv -> new HashMap<>(inv.<HashMap<String, String>>getArgument(1)));

        executorService.execute(job, "apply-step", flow(FlowType.terraformApply));

        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService, times(1)).send(eq(job), captor.capture());
        verify(dynamicCredentialsService).generateDynamicCredentialsAws(eq(job), any(), eq("apply"));
        assertThat(captor.getValue().getEnvironmentVariables())
                .containsEntry("TERRAKUBE_RUN_PHASE", "apply")
                .containsEntry("TF_VAR_terrakube_run_phase", "apply");
    }

    @Test
    void disabledRunPhaseOrUnrelatedFlagDoesNotSetRunPhaseEnvVariables() throws Exception {
        dispatchableJob();
        Variable customFlag = new Variable();
        customFlag.setKey("ENABLE_DYNAMIC_CREDENTIALS_CUSTOM");
        customFlag.setValue("true");
        customFlag.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(customFlag)));

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));

        ArgumentCaptor<ExecutorContext> firstCaptor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), firstCaptor.capture());
        verify(dynamicCredentialsService, never()).runPhase(any(), any());
        assertThat(firstCaptor.getValue().getEnvironmentVariables())
                .doesNotContainKeys("TERRAKUBE_RUN_PHASE", "TF_VAR_terrakube_run_phase");

        Variable enableAws = new Variable();
        enableAws.setKey("ENABLE_DYNAMIC_CREDENTIALS_AWS");
        enableAws.setValue("true");
        enableAws.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enableAws)));
        when(dynamicCredentialsService.runPhase(eq(job), any())).thenReturn(null);
        when(dynamicCredentialsService.generateDynamicCredentialsAws(eq(job), any(), isNull()))
                .thenAnswer(inv -> new HashMap<>(inv.<HashMap<String, String>>getArgument(1)));

        executorService.execute(job, "plan-step-2", flow(FlowType.terraformPlan));

        ArgumentCaptor<ExecutorContext> secondCaptor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService, times(2)).send(eq(job), secondCaptor.capture());
        assertThat(secondCaptor.getAllValues().get(1).getEnvironmentVariables())
                .doesNotContainKeys("TERRAKUBE_RUN_PHASE", "TF_VAR_terrakube_run_phase");
    }

    @Test
    void postApplyCustomScriptsPassesJobAndFlowAndReceivesApplyRunPhase() throws Exception {
        dispatchableJob();
        Variable enableAws = new Variable();
        enableAws.setKey("ENABLE_DYNAMIC_CREDENTIALS_AWS");
        enableAws.setValue("true");
        enableAws.setCategory(Category.ENV);
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(enableAws)));
        Flow customScriptsFlow = flow(FlowType.customScripts);
        when(dynamicCredentialsService.runPhase(job, customScriptsFlow)).thenReturn("apply");
        when(dynamicCredentialsService.generateDynamicCredentialsAws(eq(job), any(), eq("apply")))
                .thenAnswer(inv -> new HashMap<>(inv.<HashMap<String, String>>getArgument(1)));

        executorService.execute(job, "post-apply-script", customScriptsFlow);

        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), captor.capture());
        verify(dynamicCredentialsService).runPhase(job, customScriptsFlow);
        verify(dynamicCredentialsService).generateDynamicCredentialsAws(eq(job), any(), eq("apply"));
        assertThat(captor.getValue().getEnvironmentVariables())
                .containsEntry("TERRAKUBE_RUN_PHASE", "apply")
                .containsEntry("TF_VAR_terrakube_run_phase", "apply");
    }

    @Test
    void nothingIsSubmittedWhenTheWorkerLostItsExecutionLockOrTheStepIsAlreadyClaimed() throws Exception {
        dispatchableJob();
        io.terrakube.api.plugin.scheduler.ExecutionLeaseContext.bind(lease);
        when(lease.claimDispatch("plan-step")).thenReturn(false);

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(DispatchNotClaimedException.class);

        verify(persistentExecutorService, never()).send(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        verify(lease, never()).releaseDispatchClaim(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void aClaimedStepIsSubmittedOnceAndKeepsItsClaim() throws Exception {
        dispatchableJob();
        io.terrakube.api.plugin.scheduler.ExecutionLeaseContext.bind(lease);
        when(lease.claimDispatch("plan-step")).thenReturn(true);

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));

        verify(persistentExecutorService, org.mockito.Mockito.times(1)).send(org.mockito.ArgumentMatchers.eq(job), org.mockito.ArgumentMatchers.any());
        verify(lease, never()).releaseDispatchClaim(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void theClaimIsReleasedOnlyWhenTheExecutorWasNotReached() throws Exception {
        dispatchableJob();
        io.terrakube.api.plugin.scheduler.ExecutionLeaseContext.bind(lease);
        when(lease.claimDispatch("plan-step")).thenReturn(true);
        org.mockito.Mockito.doThrow(new ExecutorUnavailableException("no ready executor"))
                .when(persistentExecutorService).send(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutorUnavailableException.class);

        verify(lease).releaseDispatchClaim("plan-step");
    }

    @Test
    void theClaimIsKeptWhenExecutorUnavailableMayHaveBeenAccepted() throws Exception {
        dispatchableJob();
        io.terrakube.api.plugin.scheduler.ExecutionLeaseContext.bind(lease);
        when(lease.claimDispatch("apply-step")).thenReturn(true);
        org.mockito.Mockito.doThrow(new ExecutorUnavailableException("read timeout", null, true))
                .when(persistentExecutorService).send(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        assertThatThrownBy(() -> executorService.execute(job, "apply-step", flow(FlowType.terraformApply)))
                .isInstanceOf(ExecutorUnavailableException.class);

        verify(lease, never()).releaseDispatchClaim(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void theClaimIsKeptWhenTheOutcomeOfTheSubmissionIsUnknown() throws Exception {
        dispatchableJob();
        io.terrakube.api.plugin.scheduler.ExecutionLeaseContext.bind(lease);
        when(lease.claimDispatch("plan-step")).thenReturn(true);
        org.mockito.Mockito.doThrow(new ExecutionException("executor answered 500"))
                .when(persistentExecutorService).send(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class);

        verify(lease, never()).releaseDispatchClaim(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void shouldRejectUntrustedRemoteContentSourceInExecute() throws Exception {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("test");
        job.setOrganization(organization);
        workspace.setId(UUID.randomUUID());
        workspace.setOrganization(organization);
        workspace.setBranch("remote-content");
        workspace.setSource("https://attacker.example.com/x.tar.gz");
        workspace.setTerraformVersion("1.14.0");
        workspace.setIacType("terraform");

        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("remote-content source URL is invalid");

        verify(persistentExecutorService, never()).send(any(), any());
        verify(jobRepository, never()).save(any());
    }

    @Test
    void shouldRejectUserInfoSpoofedAndOffPathRemoteContentSourcesInExecute() throws Exception {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("test");
        job.setOrganization(organization);
        workspace.setId(UUID.randomUUID());
        workspace.setOrganization(organization);
        workspace.setBranch("remote-content");
        workspace.setTerraformVersion("1.14.0");
        workspace.setIacType("terraform");

        workspace.setSource("https://localhost@attacker.example.com/remote/tfe/v2/configuration-versions/"
                + UUID.randomUUID() + "/terraformContent.tar.gz");
        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("remote-content source URL is invalid");

        workspace.setSource("https://localhost/api/v1/organization/123");
        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("remote-content source URL is invalid");

        verify(persistentExecutorService, never()).send(any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", "https://shared.example.com"})
    void explicitHostnameWinsDuringMigration(String publicUrl) throws Exception {
        dispatchableJob();
        workspace.setBranch("remote-content");
        executorService.publicUrls = new PublicUrls(publicUrl, "localhost", "", "");
        String path = "/remote/tfe/v2/configuration-versions/" + UUID.randomUUID() + "/terraformContent.tar.gz";
        workspace.setSource("https://localhost" + path);

        executorService.execute(job, "plan-step", flow(FlowType.terraformPlan));

        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), captor.capture());
        assertThat(captor.getValue().getRemoteContentHostname()).isEqualTo("localhost");
        assertThat(captor.getValue().getRemoteContentApiBaseUrl()).isNull();
        job.setOverrideSource("https://shared.example.com/api" + path);
        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class).hasMessageContaining("remote-content source URL is invalid");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"https://shared.example.com:8443", "http://localhost:8080"})
    void singleDomainDispatchPersistsAppliedSourceAndReusesItForManualPlans(String publicUrl) throws Exception {
        dispatchableJob();
        workspace.setBranch("remote-content");
        executorService.publicUrls = new PublicUrls(publicUrl, "", "", "");
        String base = publicUrl + "/api";
        String source = base + "/remote/tfe/v2/configuration-versions/" + UUID.randomUUID() + "/terraformContent.tar.gz";
        workspace.setSource("empty");
        job.setOverrideSource(source);

        executorService.execute(job, "apply-step", flow(FlowType.terraformApply));

        verify(workspaceRepository).updateSource(workspace.getId(), source);
        assertThat(workspace.getSource()).isEqualTo(source);
        Job manual = new Job();
        manual.setId(43);
        manual.setOrganization(job.getOrganization());
        manual.setWorkspace(workspace);
        executorService.execute(manual, "plan-step", flow(FlowType.terraformPlan));

        verify(jobRepository).save(manual);
        assertThat(manual.getOverrideSource()).isEqualTo(source);
        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService, times(2)).send(any(), captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(context -> {
            assertThat(context.getRemoteContentApiBaseUrl()).isEqualTo(base);
            assertThat(context.getRemoteContentHostname()).isNull();
            assertThat(context.getSource()).isEqualTo(source);
        });
    }

    @Test
    void singleDomainRejectsLegacyPathBeforePersistenceOrDispatch() throws Exception {
        dispatchableJob();
        workspace.setBranch("remote-content");
        executorService.publicUrls = new PublicUrls("https://shared.example.com", "", "", "");
        String source = "https://shared.example.com/remote/tfe/v2/configuration-versions/abc/terraformContent.tar.gz";
        workspace.setSource(source);
        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class).hasMessageContaining("remote-content source URL is invalid");
        verify(jobRepository, never()).save(any());
        verify(persistentExecutorService, never()).send(any(), any());
    }

    @Test
    void shouldNotPersistUntrustedOverrideSourceOrAppliedSource() {
        workspace.setBranch("remote-content");
        workspace.setSource("empty");
        String malicious = "https://attacker.example.com/x.tar.gz";

        executorService.persistJobOverrideSource(job, "remote-content", malicious);
        executorService.persistAppliedConfigurationSource(job, flow(FlowType.terraformApply), malicious);

        assertThat(job.getOverrideSource()).isNull();
        assertThat(workspace.getSource()).isEqualTo("empty");
        verify(jobRepository, never()).save(any());
        verify(workspaceRepository, never()).save(any());
    }

    @Test
    void shouldValidateHostnameWithPort() {
        String id = UUID.randomUUID().toString();
        assertThat(RemoteContentSource.matchesApiBase(
                "https://localhost:8080/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz",
                "https://localhost:8080")).isTrue();
        assertThat(RemoteContentSource.matchesApiBase(
                "https://localhost:9090/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz",
                "https://localhost:8080")).isFalse();
        assertThat(RemoteContentSource.matchesApiBase(
                "https://localhost/remote/tfe/v2/configuration-versions/" + id + "/../other/terraformContent.tar.gz",
                "https://localhost")).isFalse();
        assertThat(RemoteContentSource.matchesApiBase(
                "http://localhost/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz",
                "https://localhost")).isFalse();
        assertThat(RemoteContentSource.matchesApiBase(
                "http://localhost:8080/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz",
                "https://localhost:8080")).isFalse();
    }

    @Test
    void dispatchCarriesTheOrganizationNameForTheProviderMirrorUrl() throws Exception {
        Organization organization = new Organization();
        organization.setId(UUID.randomUUID());
        organization.setName("acme");
        workspace.setId(UUID.randomUUID());
        workspace.setBranch("main");
        workspace.setSource("https://example.com/test.git");
        workspace.setTerraformVersion("1.9.0");
        job.setOrganization(organization);
        Variable executorMode = new Variable();
        executorMode.setCategory(Category.ENV);
        executorMode.setKey("TERRAKUBE_ENABLE_EPHEMERAL_EXECUTOR");
        executorMode.setValue("0");
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(executorMode)));

        executorService.execute(job, "100", flow(FlowType.terraformPlan));

        ArgumentCaptor<ExecutorContext> payload = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), payload.capture());
        assertThat(payload.getValue().getOrganizationName()).isEqualTo("acme");
    }

    @Test
    void exposeVcsTokenToScriptsRequiresPlatformFlagAndScopedGitHubAppVcs() throws Exception {
        Job vcsJob = jobWithVcsWorkspace();
        vcsJob.getWorkspace().setTerraformVersion("1.9.0");
        when(tokenService.getReadOnlyRepositoryAccessToken(vcsJob.getWorkspace().getSource(), vcsJob.getWorkspace().getVcs()))
                .thenReturn("ghs_scoped");

        // Default platform flag (false): must not expose token to scripts
        executorService.execute(vcsJob, "step-default", flow(FlowType.terraformPlan));
        ArgumentCaptor<ExecutorContext> defaultCaptor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(vcsJob), defaultCaptor.capture());
        assertThat(defaultCaptor.getValue().isExposeVcsTokenToScripts()).isFalse();

        // Platform flag enabled: GitHub App (STANDALONE, no static token) -> true
        org.springframework.test.util.ReflectionTestUtils.setField(executorService, "exposeVcsTokenToScripts", true);
        executorService.execute(vcsJob, "step-github-app", flow(FlowType.terraformPlan));
        ArgumentCaptor<ExecutorContext> appCaptor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService, times(2)).send(eq(vcsJob), appCaptor.capture());
        assertThat(appCaptor.getValue().isExposeVcsTokenToScripts()).isTrue();

        // Platform flag enabled, but scopeToSingleRepo=false -> must remain false so scripts never receive an org-wide token
        org.springframework.test.util.ReflectionTestUtils.setField(executorService, "scopeToSingleRepo", false);
        executorService.execute(vcsJob, "step-org-wide", flow(FlowType.terraformPlan));
        ArgumentCaptor<ExecutorContext> orgWideCaptor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService, times(3)).send(eq(vcsJob), orgWideCaptor.capture());
        assertThat(orgWideCaptor.getValue().isExposeVcsTokenToScripts()).isFalse();

        // Platform flag and single-repo scope enabled, but OAuth / static accessToken VCS -> must remain false
        org.springframework.test.util.ReflectionTestUtils.setField(executorService, "scopeToSingleRepo", true);
        vcsJob.getWorkspace().getVcs().setConnectionType(VcsConnectionType.OAUTH);
        vcsJob.getWorkspace().getVcs().setAccessToken("oauth-full-token");
        executorService.execute(vcsJob, "step-oauth", flow(FlowType.terraformPlan));
        ArgumentCaptor<ExecutorContext> oauthCaptor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService, times(4)).send(eq(vcsJob), oauthCaptor.capture());
        assertThat(oauthCaptor.getValue().isExposeVcsTokenToScripts()).isFalse();
    }

    @Test
    void expiredExtensionTokenDefersBeforeSubmission() throws Exception {
        Job vcsJob = jobWithVcsWorkspace();
        vcsJob.getWorkspace().setTerraformVersion("1.9.0");
        Vcs ext = new Vcs();
        ext.setId(UUID.randomUUID());
        ext.setVcsType(VcsType.GITLAB);
        ext.setConnectionType(VcsConnectionType.OAUTH);
        ext.setOrganization(vcsJob.getOrganization());
        Variable auth = new Variable();
        auth.setCategory(Category.ENV);
        auth.setKey("PRIVATE_EXTENSION_VCS_ID_AUTH");
        auth.setValue(ext.getId().toString());
        when(variableRepository.findByWorkspace(vcsJob.getWorkspace())).thenReturn(Optional.of(List.of(auth)));
        when(vcsRepository.findById(ext.getId())).thenReturn(Optional.of(ext));
        when(tokenService.currentToken(ext)).thenThrow(new OAuthUnavailableException(false));
        Flow script = flow(FlowType.terraformPlan);
        Command command = new Command();
        command.setScript("echo hi");
        script.setCommands(List.of(command));
        assertThatThrownBy(() -> executorService.execute(vcsJob, "step", script))
                .isInstanceOf(DispatchRetryableException.class);
        verify(persistentExecutorService, never()).send(any(), any());
    }

    @Test
    void privateExtensionRepoTokenOnlyAddedWhenFlowHasScripts() throws Exception {
        Job vcsJob = jobWithVcsWorkspace();
        vcsJob.getWorkspace().setTerraformVersion("1.9.0");
        when(tokenService.getReadOnlyRepositoryAccessToken(vcsJob.getWorkspace().getSource(), vcsJob.getWorkspace().getVcs()))
                .thenReturn("ghs_ws_scoped");

        UUID extensionVcsId = UUID.randomUUID();
        Vcs extVcs = new Vcs();
        extVcs.setId(extensionVcsId);
        extVcs.setVcsType(VcsType.GITHUB);
        extVcs.setConnectionType(VcsConnectionType.STANDALONE);
        extVcs.setOrganization(vcsJob.getOrganization());
        when(vcsRepository.findById(extensionVcsId)).thenReturn(Optional.of(extVcs));
        org.springframework.test.util.ReflectionTestUtils.setField(executorService, "toolsRepository", "https://github.com/example/extensions.git");
        when(tokenService.getReadOnlyRepositoryAccessToken("https://github.com/example/extensions.git", extVcs))
                .thenReturn("ghs_ext_scoped");

        Variable extAuth = new Variable();
        extAuth.setCategory(Category.ENV);
        extAuth.setKey("PRIVATE_EXTENSION_VCS_ID_AUTH");
        extAuth.setValue(extensionVcsId.toString());
        when(variableRepository.findByWorkspace(vcsJob.getWorkspace())).thenReturn(Optional.of(List.of(extAuth)));

        // Step with no scripts: must NOT attach TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN
        Flow noScriptFlow = flow(FlowType.terraformPlan);
        executorService.execute(vcsJob, "step-no-scripts", noScriptFlow);

        ArgumentCaptor<ExecutorContext> noScriptCaptor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(vcsJob), noScriptCaptor.capture());
        assertThat(noScriptCaptor.getValue().getEnvironmentVariables())
                .doesNotContainKey("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN");
        verify(tokenService, never()).getReadOnlyRepositoryAccessToken("https://github.com/example/extensions.git", extVcs);

        // Step with scripts: attaches scoped TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN
        Flow scriptFlow = flow(FlowType.terraformPlan);
        Command cmd = new Command();
        cmd.setRuntime("BASH");
        cmd.setScript("echo hi");
        cmd.setBefore(true);
        scriptFlow.setCommands(List.of(cmd));
        executorService.execute(vcsJob, "step-with-scripts", scriptFlow);

        ArgumentCaptor<ExecutorContext> withScriptCaptor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService, times(2)).send(eq(vcsJob), withScriptCaptor.capture());
        assertThat(withScriptCaptor.getValue().getEnvironmentVariables())
                .containsEntry("TERRAKUBE_PRIVATE_EXTENSION_REPO_TOKEN", "ghs_ext_scoped");
    }

    @Test
    void bootstrapAuthAttachesMintedTokensAndApiStorageStreamingFlag() throws Exception {
        String secret = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("0123456789abcdef0123456789abcdef".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var mintingService = new io.terrakube.api.plugin.security.token.InternalTokenMintingService(secret, 5, 360);
        executorService.bootstrapAuthEnabled = true;
        executorService.internalTokenMintingService = mintingService;

        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        org.setName("acme");
        workspace.setId(UUID.randomUUID());
        workspace.setOrganization(org);
        workspace.setBranch("main");
        job.setOrganization(org);

        Variable streamingVar = new Variable();
        streamingVar.setCategory(Category.ENV);
        streamingVar.setKey("TERRAKUBE_STORAGE_API_STREAMING");
        streamingVar.setValue("true");
        when(variableRepository.findByWorkspace(workspace)).thenReturn(Optional.of(List.of(streamingVar)));

        executorService.execute(job, "step-uuid-1", flow(FlowType.terraformPlan));

        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), captor.capture());
        ExecutorContext sent = captor.getValue();
        assertThat(sent.isUseApiStorageStreaming()).isTrue();
        // Tokens are minted fresh at claim time inside ExecutorClaimController.claim(), not at dispatch time
        assertThat(sent.getWorkspaceToken()).isNull();
        assertThat(sent.getExecutorServiceToken()).isNull();
        assertThat(sent.getExecutorServiceTokenExpiresAtEpochSeconds()).isNull();
    }

    @Test
    void moduleSshKeyPopulatesContextOnlyForWorkspaceOrganization() throws Exception {
        Organization orgA = new Organization();
        orgA.setId(UUID.randomUUID());
        orgA.setName("org-a");
        Organization orgB = new Organization();
        orgB.setId(UUID.randomUUID());
        orgB.setName("org-b");

        workspace.setId(UUID.randomUUID());
        workspace.setOrganization(orgA);
        workspace.setBranch("main");
        job.setOrganization(orgA);

        UUID ownKeyId = UUID.randomUUID();
        Ssh ownKey = new Ssh();
        ownKey.setId(ownKeyId);
        ownKey.setOrganization(orgA);
        ownKey.setPrivateKey("own-private-key");
        when(sshRepository.findById(ownKeyId)).thenReturn(Optional.of(ownKey));

        workspace.setModuleSshKey(ownKeyId.toString());
        executorService.execute(job, "step-own-key", flow(FlowType.terraformPlan));
        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), captor.capture());
        assertThat(captor.getValue().getModuleSshKey()).isEqualTo("own-private-key");

        UUID foreignKeyId = UUID.randomUUID();
        Ssh foreignKey = new Ssh();
        foreignKey.setId(foreignKeyId);
        foreignKey.setOrganization(orgB);
        foreignKey.setPrivateKey("foreign-private-key");
        when(sshRepository.findById(foreignKeyId)).thenReturn(Optional.of(foreignKey));

        workspace.setModuleSshKey(foreignKeyId.toString());
        assertThatThrownBy(() -> executorService.execute(job, "step-foreign-key", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("Module SSH key does not belong to the workspace organization");
        verify(persistentExecutorService, times(1)).send(eq(job), any());
    }

    @Test
    void blankModuleSshKeySkipsRepositoryLookup() throws Exception {
        Organization org = new Organization();
        org.setId(UUID.randomUUID());
        org.setName("org-a");
        workspace.setId(UUID.randomUUID());
        workspace.setOrganization(org);
        workspace.setBranch("main");
        workspace.setModuleSshKey("   ");
        job.setOrganization(org);

        executorService.execute(job, "step-blank-key", flow(FlowType.terraformPlan));
        ArgumentCaptor<ExecutorContext> captor = ArgumentCaptor.forClass(ExecutorContext.class);
        verify(persistentExecutorService).send(eq(job), captor.capture());
        assertThat(captor.getValue().getModuleSshKey()).isNull();
        verify(sshRepository, never()).findById(any());
    }

    @Test
    void rejectsForeignOrgPrivateExtensionVcsBeforeTokenFetch() throws Exception {
        Job vcsJob = jobWithVcsWorkspace();
        vcsJob.getWorkspace().setTerraformVersion("1.9.0");
        when(tokenService.getReadOnlyRepositoryAccessToken(vcsJob.getWorkspace().getSource(), vcsJob.getWorkspace().getVcs()))
                .thenReturn("ghs_ws_scoped");

        Organization otherOrg = new Organization();
        otherOrg.setId(UUID.randomUUID());
        UUID extensionVcsId = UUID.randomUUID();
        Vcs foreignExtVcs = new Vcs();
        foreignExtVcs.setId(extensionVcsId);
        foreignExtVcs.setVcsType(VcsType.GITHUB);
        foreignExtVcs.setConnectionType(VcsConnectionType.STANDALONE);
        foreignExtVcs.setOrganization(otherOrg);
        when(vcsRepository.findById(extensionVcsId)).thenReturn(Optional.of(foreignExtVcs));
        org.springframework.test.util.ReflectionTestUtils.setField(executorService, "toolsRepository", "https://github.com/example/extensions.git");

        Variable extAuth = new Variable();
        extAuth.setCategory(Category.ENV);
        extAuth.setKey("PRIVATE_EXTENSION_VCS_ID_AUTH");
        extAuth.setValue(extensionVcsId.toString());
        when(variableRepository.findByWorkspace(vcsJob.getWorkspace())).thenReturn(Optional.of(List.of(extAuth)));

        Flow scriptFlow = flow(FlowType.terraformPlan);
        Command cmd = new Command();
        cmd.setRuntime("BASH");
        cmd.setScript("echo hi");
        cmd.setBefore(true);
        scriptFlow.setCommands(List.of(cmd));

        assertThatThrownBy(() -> executorService.execute(vcsJob, "step-foreign-ext", scriptFlow))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("VCS for private extension repository does not belong to the workspace organization");
        verify(tokenService, never()).getReadOnlyRepositoryAccessToken("https://github.com/example/extensions.git", foreignExtVcs);
        verify(persistentExecutorService, never()).send(eq(vcsJob), any());
    }

    @Test
    void rejectsForeignOrgWorkspaceVcsAndSsh() throws Exception {
        Organization orgA = new Organization();
        orgA.setId(UUID.randomUUID());
        Organization orgB = new Organization();
        orgB.setId(UUID.randomUUID());

        workspace.setId(UUID.randomUUID());
        workspace.setOrganization(orgA);
        workspace.setBranch("main");
        job.setOrganization(orgA);

        Vcs foreignVcs = new Vcs();
        foreignVcs.setVcsType(VcsType.GITHUB);
        foreignVcs.setConnectionType(VcsConnectionType.STANDALONE);
        foreignVcs.setOrganization(orgB);
        workspace.setVcs(foreignVcs);

        assertThatThrownBy(() -> executorService.execute(job, "step-foreign-vcs", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("VCS does not belong to the workspace organization");
        verify(tokenService, never()).getReadOnlyRepositoryAccessToken(any(), any());
        verify(persistentExecutorService, never()).send(any(), any());

        workspace.setVcs(null);
        Ssh foreignSsh = new Ssh();
        foreignSsh.setOrganization(orgB);
        foreignSsh.setSshType(io.terrakube.api.rs.ssh.SshType.rsa);
        foreignSsh.setPrivateKey("foreign-key");
        workspace.setSsh(foreignSsh);

        assertThatThrownBy(() -> executorService.execute(job, "step-foreign-ssh", flow(FlowType.terraformPlan)))
                .isInstanceOf(ExecutionException.class)
                .hasMessageContaining("SSH does not belong to the workspace organization");
        verify(persistentExecutorService, never()).send(any(), any());
    }

    @Test
    void pullOfferLeavesNoRedisDispatchClaimEvenWhenLastSlotWasTaken() {
        dispatchableJob();
        Agent agent = new Agent();
        agent.setDispatchMode(Agent.DispatchMode.PULL);
        agent.setOrganization(job.getOrganization());
        workspace.setInheritAgent(false);
        workspace.setAgent(agent);
        var pull = mock(io.terrakube.api.plugin.scheduler.job.tcl.executor.pull.PullExecutorService.class);
        executorService.setPullExecutorService(pull);
        when(pull.available(agent, "plan-step")).thenReturn(true);
        io.terrakube.api.plugin.scheduler.ExecutionLeaseContext.bind(lease);
        when(lease.claimDispatch("plan-step")).thenReturn(true);
        assertThatThrownBy(() -> executorService.execute(job, "plan-step", flow(FlowType.terraformPlan)))
                .isInstanceOf(DispatchNotClaimedException.class);
        verify(pull).send(eq(agent), any());
        verify(lease).releaseDispatchClaim("plan-step");
    }
}
