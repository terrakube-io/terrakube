package io.terrakube.executor.service.workspace;

import java.io.*;
import java.net.*;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import io.terrakube.common.credentials.DynamicCredentialFlags;
import io.terrakube.common.routing.RemoteContentSource;
import java.util.regex.Pattern;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenRequestContext;
import com.azure.core.http.ProxyOptions;
import com.azure.core.http.netty.NettyAsyncHttpClientBuilder;
import com.azure.identity.DefaultAzureCredential;
import com.azure.identity.DefaultAzureCredentialBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.client.TerrakubeClient;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.eclipse.jgit.api.CloneCommand;
import org.eclipse.jgit.api.FetchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.TransportCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import io.terrakube.common.vcs.OriginScopedCredentialsProvider;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.SshTransport;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.transport.sshd.JGitKeyCache;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.eclipse.jgit.transport.sshd.SshdSessionFactory;
import io.terrakube.common.ssh.JGitSshDefaults;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.terraform.TerraformExecutor;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class SetupWorkspaceImpl implements SetupWorkspace {

    private static final Pattern COMMIT_ID_PATTERN = Pattern.compile("^[a-fA-F0-9]{40}$");
    static final int DEFAULT_GIT_TIMEOUT_SECONDS = 120;
    static final int CLONE_ATTEMPTS = 3;

    WorkspaceSecurity workspaceSecurity;
    boolean enableRegistrySecurity;
    TerraformExecutor terraformExecutor;
    String apiUrl;
    TerrakubeClient terrakubeClient;
    TarGzArchiver tarGzArchiver;
    // Verifies the git server's host key on SSH clones (GHSA-rm8m-crfj-q73q).
    ServerKeyDatabase serverKeyDatabase;
    ObjectMapper objectMapper;
    // JGit waits forever on a silent connection by default, holding the executor until its watchdog restarts the pod.
    int gitTimeoutSeconds;
    long cloneRetryDelayMillis = 5_000;

    public SetupWorkspaceImpl(WorkspaceSecurity workspaceSecurity, boolean enableRegistrySecurity,
                              TerraformExecutor terraformExecutor, String apiUrl, TerrakubeClient terrakubeClient,
                              TarGzArchiver tarGzArchiver, ServerKeyDatabase serverKeyDatabase,
                              ObjectMapper objectMapper) {
        this(workspaceSecurity, enableRegistrySecurity, terraformExecutor, apiUrl, terrakubeClient, tarGzArchiver,
                serverKeyDatabase, objectMapper, DEFAULT_GIT_TIMEOUT_SECONDS);
    }

    @Autowired
    public SetupWorkspaceImpl(WorkspaceSecurity workspaceSecurity,
                              @Value("${io.terrakube.client.enableSecurity}") boolean enableRegistrySecurity,
                              TerraformExecutor terraformExecutor,
                              @Value("${io.terrakube.api.url}") String apiUrl, TerrakubeClient terrakubeClient,
                              TarGzArchiver tarGzArchiver, ServerKeyDatabase serverKeyDatabase,
                              ObjectMapper objectMapper,
                              @Value("${io.terrakube.executor.git.timeoutSeconds:" + DEFAULT_GIT_TIMEOUT_SECONDS + "}") int gitTimeoutSeconds) {
        this.workspaceSecurity = workspaceSecurity;
        this.enableRegistrySecurity = enableRegistrySecurity;
        this.terraformExecutor = terraformExecutor;
        this.apiUrl = apiUrl;
        this.terrakubeClient = terrakubeClient;
        this.tarGzArchiver = tarGzArchiver;
        this.serverKeyDatabase = Objects.requireNonNull(serverKeyDatabase, "serverKeyDatabase");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.gitTimeoutSeconds = gitTimeoutSeconds;
    }

    @Override
    public File prepareWorkspace(TerraformJob terraformJob) throws WorkspaceException {
        File workspaceCloneFolder = null;
        try {
            workspaceCloneFolder = setupWorkspaceDirectory(terraformJob.getOrganizationId(),
                    terraformJob.getWorkspaceId());
            if ("policyEvaluation".equals(terraformJob.getType())) {
                log.info("policyEvaluation job detected: bypassing workspace git clone and tar.gz download (headless compliance evaluation)");
            } else if (!terraformJob.getBranch().equals("remote-content")) {
                downloadWorkspaceGit(workspaceCloneFolder, terraformJob);
            } else {
                downloadWorkspaceTarGz(workspaceCloneFolder, terraformJob);
            }

            workspaceSecurity.addTerraformCredentials(
                    terraformJob.getOrganizationId(),
                    terraformJob.getOrganizationName(),
                    terraformJob.getWorkspaceId(),
                    terraformJob.getJobId(),
                    terraformJob.getStepId());

            log.info("Executor WorkingDir: {}", workspaceCloneFolder);
            if (DynamicCredentialFlags.isEnabled(terraformJob.getEnvironmentVariables(), "ENABLE_DYNAMIC_CREDENTIALS_GCP")) {
                setupGcpDynamicCredentials(
                        workspaceCloneFolder,
                        terraformJob.getEnvironmentVariables().get("TERRAKUBE_GCP_CREDENTIALS_FILE"),
                        terraformJob.getEnvironmentVariables().get("TERRAKUBE_GCP_CREDENTIALS_CONFIG_FILE"),
                        terraformJob);
            }

            if (DynamicCredentialFlags.isEnabled(terraformJob.getEnvironmentVariables(), "ENABLE_DYNAMIC_CREDENTIALS_AWS")) {
                setupAwsDynamicCredentials(
                        workspaceCloneFolder,
                        terraformJob.getEnvironmentVariables().get("TERRAKUBE_AWS_CREDENTIALS_FILE"));
            }
            var identities = terraformJob.getAwsProviderIdentities();
            if (identities != null && !identities.isEmpty() && !"policyEvaluation".equals(terraformJob.getType())) {
                Path root = workspaceCloneFolder.toPath().toRealPath();
                String folder = terraformJob.firstFolder();
                Path workingDir = Path.of(root.toString(), folder).toRealPath();
                if (!workingDir.startsWith(root)) {
                    throw new IOException("AWS provider configuration directory is outside the workspace");
                }
                AwsProviderConfigFiles.prepare(workingDir, terraformJob, objectMapper);
                terraformJob.setAwsProviderIdentities(null);
            }
            stageTerraformInitSshKey(terraformJob);
            return workspaceCloneFolder;
        } catch (Exception e) {
            // No partial workspace is left behind (a rejected upload, a failed clone): the job fails
            // here and nothing else would remove the folder on a long-running executor.
            deleteWorkspaceFolder(workspaceCloneFolder);
            throw new WorkspaceException(e);
        }
    }

    /**
     * Deletes the folder without following the links in it: a link (from an uploaded configuration)
     * is removed itself, never the directory or file it points to.
     */
    private static void deleteWorkspaceFolder(File folder) {
        if (folder == null) {
            return;
        }
        try (var paths = Files.walk(folder.toPath())) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException | RuntimeException e) {
            log.warn("Unable to delete workspace folder {} after a failure: {}", folder, e.getMessage());
        }
    }

    private void setupAwsDynamicCredentials(File workspaceCloneFolder,
            String awsCredentialsFileContent) throws IOException {
        log.info("Generating AWS dynamic credentials files inside the workspace execution");
        File credentialsFile = new File(workspaceCloneFolder, "terrakube_config_dynamic_credentials_aws.txt");
        log.info("Writing AWS dynamic credentials to {}", credentialsFile.getAbsolutePath());
        FileUtils.writeStringToFile(credentialsFile, awsCredentialsFileContent, Charset.defaultCharset());
        log.info("AWS_WEB_IDENTITY_TOKEN_FILE set to {}", credentialsFile.getAbsolutePath());
    }

    private void setupGcpDynamicCredentials(File workspaceCloneFolder,
            String gcpCredentialsFileContent, String gcpCredentialConfigFileContent,
            TerraformJob terraformJob) throws IOException {
        File credentialsFile = new File(workspaceCloneFolder, "terrakube_dynamic_credentials.json");
        File configFile = new File(workspaceCloneFolder, "terrakube_config_dynamic_credentials.json");

        // The API-generated config JSON references the JWT file via an absolute path that
        // only the executor knows (the workspace clone directory). The API leaves a
        // ${WORKSPACE_DIRECTORY} placeholder in the credential_source.file field; we
        // substitute it here with the actual clone path before writing the file.
        String resolvedConfig = gcpCredentialConfigFileContent.replace(
                "${WORKSPACE_DIRECTORY}", workspaceCloneFolder.getAbsolutePath());

        log.info("Writing GCP dynamic credentials JWT to {}", credentialsFile.getAbsolutePath());
        FileUtils.writeStringToFile(credentialsFile, gcpCredentialsFileContent, Charset.defaultCharset());
        log.info("Writing GCP dynamic credentials config to {}", configFile.getAbsolutePath());
        FileUtils.writeStringToFile(configFile, resolvedConfig, Charset.defaultCharset());
        // Point GOOGLE_APPLICATION_CREDENTIALS to the generated config file path
        terraformJob.getEnvironmentVariables().put("GOOGLE_APPLICATION_CREDENTIALS", configFile.getAbsolutePath());
    }

    private File setupWorkspaceDirectory(String organizationId, String workspaceId) throws IOException {
        String userHomeDirectory = FileUtils.getUserDirectoryPath();
        log.info("User Home Directory: {}", userHomeDirectory);

        String terrakubeDirectory = String.format("%s/.terraform-spring-boot/executor", userHomeDirectory);
        FileUtils.forceMkdir(new File(terrakubeDirectory));

        String executorPath = Files.createTempDirectory(Path.of(terrakubeDirectory), "tmp").toFile().getAbsolutePath();
        File executorFolder = new File(executorPath);
        FileUtils.forceMkdir(executorFolder);
        FileUtils.cleanDirectory(executorFolder);
        log.info("Workspace git clone directory: {} for organizationId: {} and workspaceId: {}",
                executorFolder.getPath(), organizationId, workspaceId);
        return executorFolder;
    }

    private void downloadWorkspaceGit(File gitCloneFolder, TerraformJob terraformJob)
            throws GitAPIException, IOException {
        // Resolved once and shared with the ref probe: for AZURE_SP_MI this acquires a token
        // over the network, and nothing caches it between calls.
        CredentialsProvider credentialsProvider = credentialsProvider(terraformJob);
        String branchRef = resolveBranchRef(terraformJob, credentialsProvider);
        if (terraformJob.isSsh()) {
            URIish root;
            try {
                root = new URIish(terraformJob.getSource());
            } catch (java.net.URISyntaxException e) {
                throw new IOException("Invalid SSH source URI", e);
            }
            try (SshCredentials sshCredentials = sshCredentials(terraformJob)) {
                CloneCommand cloneCommand = Git.cloneRepository()
                        .setURI(terraformJob.getSource())
                        .setDirectory(gitCloneFolder)
                        .setBranch(terraformJob.getBranch())
                        .setTransportConfigCallback(transport -> {
                            if (transport instanceof SshTransport ssh) {
                                if (!sameSshOrigin(root, transport.getURI())) {
                                    throw new IllegalArgumentException("SSH submodule must use the workspace SSH origin");
                                }
                                ssh.setSshSessionFactory(sshCredentials.sessionFactory());
                            }
                        })
                        .setCloneSubmodules(true)
                        .setTimeout(gitTimeoutSeconds);

                cloneCommand.setDepth(1);
                cloneCommand.setBranchesToClone(List.of(branchRef));
                cloneWithRetry(cloneCommand, terraformJob.getSource());
            }
        } else {
            CloneCommand cloneCommand = Git.cloneRepository()
                    .setURI(terraformJob.getSource())
                    .setDirectory(gitCloneFolder)
                    .setCredentialsProvider(credentialsProvider)
                    .setBranch(terraformJob.getBranch())
                    .setCloneSubmodules(true)
                    .setTimeout(gitTimeoutSeconds);

            cloneCommand.setDepth(1);
            cloneCommand.setBranchesToClone(List.of(branchRef));
            try {
                cloneWithRetry(cloneCommand, terraformJob.getSource());
            } catch (GitAPIException e) {
                if ("GITHUB".equals(terraformJob.getVcsType())
                        && "STANDALONE".equals(terraformJob.getConnectionType())
                        && new File(gitCloneFolder, ".gitmodules").exists()) {
                    throw new IOException(
                            "Failed to clone Git submodules for " + terraformJob.getSource()
                                    + ". If io.terrakube.vcs.github.scope-to-single-repo is enabled (the default), "
                                    + "GitHub App job tokens are scoped read-only to the workspace repository only and "
                                    + "cannot clone private submodules in other repositories. Use SSH keys, Terrakube "
                                    + "Registry modules, verify the GitHub App installation has access to the submodule "
                                    + "repositories, or configure io.terrakube.vcs.github.scope-to-single-repo=false "
                                    + "if cross-repository read-only submodule access is required.",
                            e);
                }
                throw e;
            }
        }

        if (terraformJob.getCommitId() != null && !terraformJob.getCommitId().isBlank()) {
            checkoutCommitId(gitCloneFolder, terraformJob);
            requireCommitOnBranch(gitCloneFolder, terraformJob);
            getCommitId(gitCloneFolder, terraformJob.getCommitId());
        } else {
            requireCommitOnBranch(gitCloneFolder, terraformJob);
            getCommitId(gitCloneFolder, null);
        }

        log.info("Git clone: {} Branch: {} Folder {}", terraformJob.getSource(), terraformJob.getBranch(),
                gitCloneFolder.getPath());
    }

    /**
     * The branch field also accepts a tag name, so the namespace has to be resolved before the
     * fetch can be restricted to a single ref.
     */
    private String resolveBranchRef(TerraformJob terraformJob, CredentialsProvider credentialsProvider)
            throws IOException {
        String headRef = Constants.R_HEADS + terraformJob.getBranch();
        String tagRef = Constants.R_TAGS + terraformJob.getBranch();

        // SSH material exists only in SshCredentials' system temporary directory and is removed
        // when this trusted ref probe completes, before repository-controlled code can run.
        try (SshCredentials sshCredentials = sshCredentials(terraformJob)) {
            SshdSessionFactory sshSessionFactory = sshCredentials == null ? null : sshCredentials.sessionFactory();
            Map<String, Ref> remoteRefs = configureTransport(
                    Git.lsRemoteRepository().setRemote(terraformJob.getSource()), sshSessionFactory,
                    credentialsProvider)
                    .setHeads(true)
                    .setTags(true)
                    .callAsMap();
            return !remoteRefs.containsKey(headRef) && remoteRefs.containsKey(tagRef) ? tagRef : headRef;
        } catch (GitAPIException e) {
            // Narrowing is an optimisation, so a failed probe defers to the clone, which reports
            // transport and credential problems in the terms callers already expect.
            log.warn("Unable to list refs for {}: {}", terraformJob.getSource(), e.getMessage());
            return headRef;
        }
    }

    // A scp-style Git URL has no scheme and uses the default SSH port.
    static boolean sameSshOrigin(URIish root, URIish target) {
        return isSshRemote(root) && isSshRemote(target)
                && OriginScopedCredentialsProvider.sameHost(root.getHost(), target.getHost())
                && (root.getPort() < 0 ? 22 : root.getPort()) == (target.getPort() < 0 ? 22 : target.getPort());
    }

    private static boolean isSshRemote(URIish uri) {
        if (uri == null || uri.getHost() == null || uri.getHost().isBlank()) {
            return false;
        }
        String scheme = uri.getScheme();
        return scheme == null || "ssh".equalsIgnoreCase(scheme) || "git+ssh".equalsIgnoreCase(scheme)
                || "ssh+git".equalsIgnoreCase(scheme);
    }

    private CredentialsProvider credentialsProvider(TerraformJob terraformJob) throws IOException {
        CredentialsProvider credentialsProvider = terraformJob.isSsh() ? null
                : setupCredentials(terraformJob.getVcsType(), terraformJob.getConnectionType(), terraformJob.getAccessToken());
        if (credentialsProvider == null) {
            return null;
        }
        try {
            return new OriginScopedCredentialsProvider(credentialsProvider, new URIish(terraformJob.getSource()));
        } catch (java.net.URISyntaxException e) {
            throw new IOException("Invalid VCS source URI", e);
        }
    }

    /**
     * A network failure (a timeout, a refused or dropped connection) is often over by the next attempt, so the clone
     * is tried again instead of failing the run. Other transport errors, such as a refused login or host key, are not.
     * A failed clone removes what it wrote, so each attempt starts from an empty folder.
     */
    void cloneWithRetry(CloneCommand cloneCommand, String source) throws GitAPIException {
        for (int attempt = 1; ; attempt++) {
            try (Git ignored = cloneCommand.call()) {
                return;
            } catch (TransportException e) {
                if (attempt >= CLONE_ATTEMPTS || !isNetworkFailure(e)) {
                    throw e;
                }
                log.warn("Clone of {} failed (attempt {} of {}), retrying: {}", source, attempt, CLONE_ATTEMPTS,
                        e.getMessage());
                try {
                    Thread.sleep(cloneRetryDelayMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    static boolean isNetworkFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedIOException || cause instanceof SocketException) {
                return true;
            }
        }
        return false;
    }

    private <C extends TransportCommand<C, ?>> C configureTransport(C command,
            SshdSessionFactory sshSessionFactory, CredentialsProvider credentialsProvider) {
        command.setTimeout(gitTimeoutSeconds);
        if (sshSessionFactory != null) {
            return command.setTransportConfigCallback(
                    transport -> ((SshTransport) transport).setSshSessionFactory(sshSessionFactory));
        }
        if (credentialsProvider != null) {
            command.setCredentialsProvider(credentialsProvider);
        }
        return command;
    }

    /**
     * Refuses to go on unless the checked-out commit is on the branch the API named. A workspace that restricts apply
     * to its configured branch sends it for apply and destroy steps: a commit fetched by id can live on another
     * branch, or in a fork, and would otherwise run under the name of the configured one.
     */
    void requireCommitOnBranch(File gitCloneFolder, TerraformJob terraformJob) throws GitAPIException, IOException {
        String branch = terraformJob.getRequireCommitOnBranch();
        if (branch == null || branch.isBlank()) {
            return;
        }
        try (Git git = Git.open(gitCloneFolder)) {
            Repository repository = git.getRepository();
            ObjectId commit = repository.resolve(Constants.HEAD);
            ObjectId tip = branchTip(repository, branch);
            boolean fetchedWithHistory = false;
            if (tip == null) {
                // The run is on another ref than the required branch, for example the tag of a release. Fetch the
                // branch with its history, which is what the check walks.
                fetchedWithHistory = fetchRequiredBranch(git, gitCloneFolder, terraformJob, branch);
                tip = branchTip(repository, branch);
            }
            if (tip == null) {
                throw new IOException("Cannot check that commit " + shortId(commit) + " is on branch " + branch
                        + " because that branch was not fetched.");
            }
            if (commit.equals(tip)) {
                return;
            }
            if (!fetchedWithHistory && !repository.getObjectDatabase().getShallowCommits().isEmpty()) {
                // The history between the commit and the tip is not here yet.
                unshallowRepository(git, gitCloneFolder, terraformJob);
            }
            try (RevWalk walk = new RevWalk(repository)) {
                if (!walk.isMergedInto(walk.parseCommit(commit), walk.parseCommit(tip))) {
                    throw new IOException("Commit " + shortId(commit) + " is not on branch " + branch
                            + ". This workspace only runs apply and destroy from commits on that branch.");
                }
            }
        }
    }

    /** Fetches the required branch, or the tag of that name, with its history. @return whether one was fetched */
    private boolean fetchRequiredBranch(Git git, File gitCloneFolder, TerraformJob terraformJob, String branch) {
        for (String refSpec : List.of(
                "+" + Constants.R_HEADS + branch + ":" + Constants.R_REMOTES + "origin/" + branch,
                "+" + Constants.R_TAGS + branch + ":" + Constants.R_TAGS + branch)) {
            try (SshCredentials sshCredentials = sshCredentials(terraformJob)) {
                configureFetchCommand(git.fetch(), sessionFactory(sshCredentials), terraformJob)
                        .setRefSpecs(new RefSpec(refSpec))
                        .call();
                return true;
            } catch (GitAPIException | IOException e) {
                log.info("Could not fetch {} from {}: {}", refSpec, terraformJob.getSource(), e.getMessage());
            }
        }
        return false;
    }

    /** The tip of the branch, or of the tag when the workspace branch names one. */
    private static ObjectId branchTip(Repository repository, String branch) throws IOException {
        Ref ref = repository.exactRef(Constants.R_REMOTES + "origin/" + branch);
        if (ref == null) {
            ref = repository.exactRef(Constants.R_TAGS + branch);
        }
        if (ref == null) {
            return null;
        }
        Ref peeled = repository.getRefDatabase().peel(ref);
        return peeled.getPeeledObjectId() != null ? peeled.getPeeledObjectId() : peeled.getObjectId();
    }

    private static String shortId(ObjectId id) {
        return id == null ? "(none)" : id.abbreviate(8).name();
    }

    private void checkoutCommitId(File gitCloneFolder, TerraformJob terraformJob) throws GitAPIException, IOException {
        String commitId = terraformJob.getCommitId();
        try (Git git = Git.open(gitCloneFolder)) {
            if (COMMIT_ID_PATTERN.matcher(commitId).matches() && !commitExists(git, commitId)) {
                fetchMissingCommit(git, gitCloneFolder, terraformJob, commitId);
            }
            log.info("Checkout commit id {}", commitId);
            git.checkout().setName(commitId).call();
        }
    }

    private boolean commitExists(Git git, String commitId) throws IOException {
        ObjectId objectId = git.getRepository().resolve(commitId);
        if (objectId == null) {
            return false;
        }

        try (RevWalk revWalk = new RevWalk(git.getRepository())) {
            revWalk.parseCommit(objectId);
            return true;
        } catch (MissingObjectException _) {
            return false;
        }
    }

    private void fetchMissingCommit(Git git, File gitCloneFolder, TerraformJob terraformJob, String commitId)
            throws GitAPIException, IOException {
        try {
            fetchCommitById(git, gitCloneFolder, terraformJob, commitId);
        } catch (GitAPIException e) {
            log.warn("Unable to fetch commit id {} directly. Unshallowing branch {}: {}", commitId,
                    terraformJob.getBranch(), e.getMessage());
            unshallowRepository(git, gitCloneFolder, terraformJob);
        }
    }

    void fetchCommitById(Git git, File gitCloneFolder, TerraformJob terraformJob, String commitId)
            throws GitAPIException, IOException {
        log.info("Fetching missing commit id {} with depth 1", commitId);
        try (SshCredentials sshCredentials = sshCredentials(terraformJob)) {
            configureFetchCommand(git.fetch(), sessionFactory(sshCredentials), terraformJob)
                    .setRefSpecs(new RefSpec(commitId))
                    .setDepth(1)
                    .call();
        }
    }

    void unshallowRepository(Git git, File gitCloneFolder, TerraformJob terraformJob)
            throws GitAPIException, IOException {
        try (SshCredentials sshCredentials = sshCredentials(terraformJob)) {
            configureFetchCommand(git.fetch(), sessionFactory(sshCredentials), terraformJob)
                    .setUnshallow(true)
                    .call();
        }
    }

    private FetchCommand configureFetchCommand(FetchCommand fetchCommand,
            SshdSessionFactory sshSessionFactory, TerraformJob terraformJob) throws IOException {
        fetchCommand.setRemote("origin");
        return configureTransport(fetchCommand, sshSessionFactory, credentialsProvider(terraformJob));
    }

    static void validateConfigurationVersionSource(String source, String configuredApiUrl) throws IOException {
        validateConfigurationVersionSource(source, configuredApiUrl, null);
    }

    static void validateConfigurationVersionSource(
            String source, String configuredApiUrl, String expectedHostname) throws IOException {
        validateConfigurationVersionSource(source, configuredApiUrl, expectedHostname, null);
    }

    static void validateConfigurationVersionSource(
            String source, String configuredApiUrl, String expectedHostname, String publicApiBaseUrl) throws IOException {
        boolean trustedPublicUrl = publicApiBaseUrl != null
                ? RemoteContentSource.matchesApiBase(source, publicApiBaseUrl)
                        && "/api".equals(URI.create(publicApiBaseUrl.trim()).getRawPath())
                : expectedHostname != null && !expectedHostname.contains("/")
                        && RemoteContentSource.matchesApiBase(source, "https://" + expectedHostname.trim());
        if (!trustedPublicUrl && !RemoteContentSource.matchesLegacyClientOrigin(source, configuredApiUrl)) {
            throw new IOException("Refusing to download remote-content configuration from untrusted URL: " + source);
        }
    }

    private void downloadWorkspaceTarGz(File tarGzFolder, TerraformJob terraformJob) throws IOException, URISyntaxException {
        String organizationId = terraformJob.getOrganizationId();
        String jobId = terraformJob.getJobId();
        String source = terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getOverrideSource();
        log.info("Download workspace from source: {}", source);
        if (source == null || source.isBlank()) {
            throw new IOException(
                    "No configuration tarball URL is set for job " + jobId
                            + " (overrideSource is null). The workspace branch is 'remote-content' but no configuration"
                            + " has been uploaded — upload it via the terraform CLI or attach a VCS connection before running.");
        }
        validateConfigurationVersionSource(source, this.apiUrl, terraformJob.getRemoteContentHostname(),
                terraformJob.getRemoteContentApiBaseUrl());

        File terraformTarGz = new File(tarGzFolder.getPath() + "/terraformContent.tar.gz");
        URL url = new URI(source.trim()).toURL();
        URLConnection urlConnection = url.openConnection();
        if (!(urlConnection instanceof HttpURLConnection httpConnection)) {
            throw new IOException("Refusing to download remote-content configuration from non-HTTP URL: " + source);
        }
        httpConnection.setInstanceFollowRedirects(false);
        String scopedToken = workspaceSecurity.generateAccessToken(
                1,
                organizationId,
                terraformJob.getWorkspaceId(),
                jobId,
                terraformJob.getStepId());
        httpConnection.setRequestProperty("Authorization", "Bearer " + scopedToken);

        int statusCode = httpConnection.getResponseCode();
        if (statusCode >= 300 && statusCode < 400) {
            throw new IOException("Refusing HTTP redirect (" + statusCode + ") when downloading remote-content configuration");
        }

        try (InputStream responseStream = httpConnection.getInputStream();
             OutputStream stream = new FileOutputStream(terraformTarGz)) {
            IOUtils.copy(responseStream, stream);
        }

        if (terraformTarGz.length() == 0) {
            // A storage read failure upstream (api module) should surface as a 503, but if one
            // still slips through as empty bytes, fail clearly here instead of letting gzip
            // parsing produce the confusing "Input is not in the .gz format" error (#3671).
            throw new IOException("downloaded configuration tarball was empty for job " + jobId);
        }

        extractTarGZ(new FileInputStream(terraformTarGz), tarGzFolder.getPath());
    }

    public void extractTarGZ(InputStream in, String destinationFilePath) throws IOException {
        tarGzArchiver.extract(in, destinationFilePath);
    }

    private void getCommitId(File gitCloneFolder, String commitId) throws GitAPIException, IOException {
        if (commitId == null) {
            RevCommit latestCommit = Git.init().setDirectory(gitCloneFolder).call().log().setMaxCount(1).call()
                    .iterator()
                    .next();
            String latestCommitHash = latestCommit.getName();
            log.info("Commit Id: {}", latestCommitHash);
            String commitInfoFile = String.format("%s/commitHash.info", gitCloneFolder.getCanonicalPath());
            log.info("Writing commit id to {}", commitInfoFile);
            FileUtils.writeStringToFile(new File(commitInfoFile), latestCommitHash, Charset.defaultCharset());
        } else {
            String commitIdFile = String.format("%s/commitHash.info", gitCloneFolder.getCanonicalPath());
            FileUtils.writeStringToFile(new File(commitIdFile), commitId, Charset.defaultCharset());
        }
    }

    private SshCredentials sshCredentials(TerraformJob terraformJob) throws IOException {
        if (!terraformJob.isSsh()) {
            return null;
        }
        TemporarySshKey key = TemporarySshKey.create(terraformJob.getAccessToken());
        try {
            return new SshCredentials(key, getSshdSessionFactory(key.directory()));
        } catch (IOException | RuntimeException error) {
            key.close();
            throw error;
        }
    }

    private static SshdSessionFactory sessionFactory(SshCredentials sshCredentials) {
        return sshCredentials == null ? null : sshCredentials.sessionFactory();
    }

    private SshdSessionFactory getSshdSessionFactory(File sshDir) throws IOException {
        return JGitSshDefaults.builder(serverKeyDatabase)
                .setPreferredAuthentications("publickey")
                .setSshDirectory(sshDir)
                .build(new JGitKeyCache());
    }

    private static void stageTerraformInitSshKey(TerraformJob terraformJob) {
        String privateKey = terraformJob.getModuleSshKey();
        if ((privateKey == null || privateKey.isBlank()) && terraformJob.isSsh()) {
            privateKey = terraformJob.getAccessToken();
        }
        if (privateKey != null && !privateKey.isBlank()) {
            terraformJob.stageInitSshPrivateKey(privateKey);
        }
        terraformJob.setModuleSshKey(null);
        if (terraformJob.isSsh()) {
            terraformJob.setAccessToken(null);
        }
    }

    private record SshCredentials(TemporarySshKey key, SshdSessionFactory sessionFactory) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            try {
                sessionFactory.close();
            } finally {
                key.close();
            }
        }
    }

    public CredentialsProvider setupCredentials(String vcsType, String connectionType, String accessToken) {
        CredentialsProvider credentialsProvider = null;
        log.info("VCS type: {}, VCS connection type {}", vcsType, connectionType);
        switch (vcsType) {
            case "GITHUB":
                if (connectionType.equals("OAUTH")) {
                    credentialsProvider = new UsernamePasswordCredentialsProvider(accessToken, "");
                } else {
                    credentialsProvider = new UsernamePasswordCredentialsProvider("x-access-token", accessToken);
                }
                break;
            case "BITBUCKET":
                credentialsProvider = new UsernamePasswordCredentialsProvider("x-token-auth", accessToken);
                break;
            case "GITLAB":
                credentialsProvider = new UsernamePasswordCredentialsProvider("oauth2", accessToken);
                break;
            case "AZURE_DEVOPS":
                credentialsProvider = new UsernamePasswordCredentialsProvider("dummy", accessToken);
                break;
            case "AZURE_SP_MI":
                credentialsProvider = new UsernamePasswordCredentialsProvider("dummy", getAzureDefaultToken());
                break;
            default:
                credentialsProvider = null;
                break;
        }
        return credentialsProvider;
    }

    public String getAzureDefaultToken() {
        String AZURE_DEVOPS_SCOPE = "499b84ac-1321-427f-aa17-267ca6975798/.default"; // Azure DevOps scope
        try {
            DefaultAzureCredentialBuilder credentialBuilder = new DefaultAzureCredentialBuilder();

            String proxyHost = System.getProperty("http.proxyHost");
            String proxyPort = System.getProperty("http.proxyPort");
            if (proxyHost != null && !proxyHost.isEmpty() && proxyPort != null && !proxyPort.isEmpty()) {
                ProxyOptions proxyOptions = new ProxyOptions(
                        ProxyOptions.Type.HTTP,
                        new InetSocketAddress(
                                proxyHost,
                                Integer.parseInt(proxyPort)
                        )
                );

                String proxyUser = System.getProperty("http.proxyUser");
                String proxyPassword = System.getProperty("http.proxyPassword");
                if (proxyUser != null && !proxyUser.isEmpty() && proxyPassword != null && !proxyPassword.isEmpty()) {

                    proxyOptions.setCredentials(
                            proxyUser,
                            proxyPassword
                    );
                }
                credentialBuilder.httpClient(
                        new NettyAsyncHttpClientBuilder().proxy(proxyOptions).build()
                );
            }

            DefaultAzureCredential credential = credentialBuilder.build();
            TokenRequestContext requestContext = new TokenRequestContext()
                    .setScopes(Collections.singletonList(AZURE_DEVOPS_SCOPE));
            AccessToken accessToken = credential.getToken(requestContext).block();
            if (accessToken == null || accessToken.getToken() == null) {
                throw new Exception("Failed to acquire Azure Managed Identity token. Check your environment configuration.");
            }
            return accessToken.getToken();
        } catch (Exception ex) {
            log.error("Error getting Azure Default Token: {}", ex.getMessage());
            return "";
        }
    }

}
