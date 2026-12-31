package io.terrakube.executor.service.workspace;

import io.terrakube.common.vcs.OriginScopedCredentialsProvider;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Optional;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.job.Job;
import io.terrakube.client.model.organization.job.JobAttributes;
import io.terrakube.client.model.organization.job.step.Step;
import io.terrakube.client.model.response.ResponseWithInclude;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.apache.commons.io.FileUtils;
import org.apache.tools.tar.TarEntry;
import org.apache.tools.tar.TarOutputStream;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import io.terrakube.common.ssh.JGitSshDefaults;
import io.terrakube.common.ssh.KnownHostKeys;
import io.terrakube.common.ssh.SshHostKeyPins;
import io.terrakube.common.ssh.VerifyingServerKeyDatabase;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.api.errors.InvalidRemoteException;
import org.eclipse.jgit.api.errors.RefNotFoundException;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.junit.ssh.SshTestGitServer;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.SshTransport;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.sshd.JGitKeyCache;
import org.eclipse.jgit.transport.sshd.ServerKeyDatabase;
import org.eclipse.jgit.transport.sshd.SshdSessionFactory;
import org.eclipse.jgit.transport.sshd.SshdSessionFactoryBuilder;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.terrakube.executor.service.executor.ExecutorJobResult;
import io.terrakube.common.credentials.AwsWebIdentity;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.terraform.TerraformExecutor;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;

public class SetupWorkspaceTest {
    @TempDir
    Path testHome;
    private String userHome;

    @BeforeEach
    public void setUp() throws IOException {
        userHome = System.getProperty("user.home");
        System.setProperty("user.home", testHome.toFile().getCanonicalPath());
    }

    @AfterEach
    public void tearDown() {
        System.setProperty("user.home", userHome);
    }

    private TerraformJob baseGitJob() {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("ze-org");
        job.setWorkspaceId("ze-ws");
        job.setFolder("executor/src/test/resources/terraform/hello-world");
        job.setVcsType("LOCAL");
        job.setConnectionType("");
        job.setAccessToken("");
        job.setEnvironmentVariables(new HashMap<String, String>());
        return job;
    }

    private TerraformJob successfulGitJob() throws Exception {
        TerraformJob job = baseGitJob();
        File sourceRepository = Files.createTempDirectory(testHome, "terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, job.getFolder() + "/main.tf", "terraform");
            job.setSource(sourceRepository.toURI().toString());
            job.setBranch(sourceGit.getRepository().getBranch());
        }
        return job;
    }

    private URI terraformTarGz() throws IOException {
        File tgzFile = File.createTempFile("successfulTarGzJob", ".tar.gz");
        GzipCompressorOutputStream tgz = new GzipCompressorOutputStream(new FileOutputStream(tgzFile));
        try (TarOutputStream tar = new TarOutputStream(tgz)) {
            File tf = File.createTempFile("tfMain", ".tf");
            FileUtils.writeStringToFile(tf, "", StandardCharsets.US_ASCII, false);
            TarEntry tfEntry = new TarEntry(tf, "main.tf");
            tar.putNextEntry(tfEntry);
            tar.closeEntry();

            tf = File.createTempFile("tfVariables", ".tf");
            FileUtils.writeStringToFile(tf, "", StandardCharsets.US_ASCII, false);
            tfEntry = new TarEntry(tf, "variables.tf");
            tar.putNextEntry(tfEntry);
            tar.closeEntry();
            return tgzFile.toURI();
        }
    }

    private URI executableScriptTarGz() throws IOException {
        File tgzFile = File.createTempFile("executableScriptTarGz", ".tar.gz");
        GzipCompressorOutputStream tgz = new GzipCompressorOutputStream(new FileOutputStream(tgzFile));
        try (TarOutputStream tar = new TarOutputStream(tgz)) {
            File tf = File.createTempFile("tfMain", ".tf");
            FileUtils.writeStringToFile(tf, "", StandardCharsets.US_ASCII, false);
            TarEntry tfEntry = new TarEntry(tf, "main.tf");
            tfEntry.setMode(0100644);
            tar.putNextEntry(tfEntry);
            tar.closeEntry();

            File script = File.createTempFile("script", ".sh");
            FileUtils.writeStringToFile(script, "", StandardCharsets.US_ASCII, false);
            TarEntry scriptEntry = new TarEntry(script, "scripts/run.sh");
            scriptEntry.setMode(0100755);
            tar.putNextEntry(scriptEntry);
            tar.closeEntry();
            return tgzFile.toURI();
        }
    }

    private SetupWorkspace standardSetupWorkspaceImpl(TerraformJob job) {
        String overrideSource = job != null && "remote-content".equals(job.getBranch()) ? job.getSource() : null;
        return new SetupWorkspaceImpl(new NoopWorkspaceSecurity(), false, new NoopTerraformExecutor(),
                "https://terrakube-api.example.com", terrakubeClient(overrideSource), new TarGzArchiver(),
                pinOnFirstUse(), new ObjectMapper());
    }

    private static TerrakubeClient terrakubeClient(String overrideSource) {
        return (TerrakubeClient) Proxy.newProxyInstance(TerrakubeClient.class.getClassLoader(),
                new Class[] { TerrakubeClient.class }, (proxy, method, args) -> {
                    if (method.getDeclaringClass().equals(Object.class)) {
                        return switch (method.getName()) {
                            case "equals" -> proxy == args[0];
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "toString" -> "TerrakubeClient test proxy";
                            default -> null;
                        };
                    }
                    if ("getJobById".equals(method.getName())) {
                        JobAttributes attributes = new JobAttributes();
                        attributes.setOverrideSource(overrideSource);
                        Job job = new Job();
                        job.setAttributes(attributes);
                        ResponseWithInclude<Job, Step> response = new ResponseWithInclude<>();
                        response.setData(job);
                        return response;
                    }
                    return null;
                });
    }

    private static class NoopWorkspaceSecurity implements WorkspaceSecurity {
        @Override
        public void addTerraformCredentials(String organizationId, String organizationName, String workspaceId,
                                            String jobId, String stepId) {
            // no-op: this test double doesn't exercise credential setup
        }

        @Override
        public String generateAccessToken(int minutes, String organizationId, String workspaceId, String jobId, String stepId) {
            return "test-token";
        }

        @Override
        public String generateServiceToken(int minutes, String organizationId, String jobId, String stepId) {
            return "test-token";
        }
    }

    private static class NoopTerraformExecutor implements TerraformExecutor {
        @Override
        public ExecutorJobResult plan(TerraformJob terraformJob, File workingDirectory, boolean isDestroy) {
            return null;
        }

        @Override
        public ExecutorJobResult apply(TerraformJob terraformJob, File workingDirectory) {
            return null;
        }

        @Override
        public ExecutorJobResult destroy(TerraformJob terraformJob, File workingDirectory) {
            return null;
        }

        @Override
        public String version() {
            return "";
        }

        @Override
        public void installBinary(TerraformJob terraformJob) {
        }
    }

    private TerraformJob localGitJob(File sourceRepository, String branch) {
        TerraformJob job = baseGitJob();
        job.setSource(sourceRepository.toURI().toString());
        job.setBranch(branch);
        return job;
    }

    private RevCommit commitFile(Git git, String fileName, String fileContent) throws Exception {
        File file = FileUtils.getFile(git.getRepository().getWorkTree(), fileName);
        FileUtils.forceMkdirParent(file);
        FileUtils.writeStringToFile(file, fileContent, StandardCharsets.UTF_8);
        git.add().addFilepattern(fileName).call();
        return git.commit()
                .setMessage(fileContent)
                .setAuthor("Terrakube Test", "test@example.com")
                .setCommitter("Terrakube Test", "test@example.com")
                .call();
    }

    private static List<String> refNames(Git git, String prefix) throws IOException {
        return git.getRepository().getRefDatabase().getRefsByPrefix(prefix).stream()
                .map(Ref::getName)
                .sorted()
                .toList();
    }

    private static class UnshallowRecordingSetupWorkspace extends SetupWorkspaceImpl {
        boolean unshallowRepositoryCalled;

        UnshallowRecordingSetupWorkspace() {
            super(new NoopWorkspaceSecurity(), false, new NoopTerraformExecutor(),
                    "https://terrakube-api.example.com", terrakubeClient(null), new TarGzArchiver(),
                    pinOnFirstUse(), new ObjectMapper());
        }

        @Override
        void unshallowRepository(Git git, File gitCloneFolder, TerraformJob terraformJob)
                throws GitAPIException, IOException {
            unshallowRepositoryCalled = true;
            super.unshallowRepository(git, gitCloneFolder, terraformJob);
        }
    }

    private static class RejectingShaFetchSetupWorkspace extends SetupWorkspaceImpl {
        boolean unshallowRepositoryCalled;

        RejectingShaFetchSetupWorkspace() {
            super(new NoopWorkspaceSecurity(), false, new NoopTerraformExecutor(),
                    "https://terrakube-api.example.com", terrakubeClient(null), new TarGzArchiver(),
                    pinOnFirstUse(), new ObjectMapper());
        }

        @Override
        void fetchCommitById(Git git, File gitCloneFolder, TerraformJob terraformJob, String commitId)
                throws GitAPIException {
            throw new TransportException("SHA-in-want rejected");
        }

        @Override
        void unshallowRepository(Git git, File gitCloneFolder, TerraformJob terraformJob)
                throws GitAPIException, IOException {
            unshallowRepositoryCalled = true;
            super.unshallowRepository(git, gitCloneFolder, terraformJob);
        }
    }

    @Test
    public void downloadsAndChecksOutGitRepository() throws Exception {
        TerraformJob job = successfulGitJob();
        SetupWorkspace setup = standardSetupWorkspaceImpl(job);
        File workspaceDir = setup.prepareWorkspace(job);
        File terrformDir = FileUtils.getFile(workspaceDir, job.getFolder(), "main.tf");
        Assertions.assertTrue(terrformDir.exists());
    }

    @Test
    public void performsShallowCloneWhenNoCommitIdRequested() throws Exception {
        TerraformJob job = successfulGitJob();
        SetupWorkspace setup = standardSetupWorkspaceImpl(job);
        File workspaceDir = setup.prepareWorkspace(job);
        File shallowMarker = FileUtils.getFile(workspaceDir, ".git", "shallow");
        Assertions.assertTrue(shallowMarker.exists());
    }

    @Test
    public void checksOutRecordedCommitAfterSourceBranchAdvancesFromShallowClone() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            RevCommit plannedCommit = commitFile(sourceGit, "main.tf", "planned");
            String branch = sourceGit.getRepository().getBranch();

            TerraformJob planJob = localGitJob(sourceRepository, branch);
            SetupWorkspace setup = standardSetupWorkspaceImpl(planJob);
            File planWorkspaceDir = setup.prepareWorkspace(planJob);

            Assertions.assertTrue(FileUtils.getFile(planWorkspaceDir, ".git", "shallow").exists());
            Assertions.assertEquals(plannedCommit.getName(), FileUtils.readFileToString(
                    FileUtils.getFile(planWorkspaceDir, "commitHash.info"), Charset.defaultCharset()));

            commitFile(sourceGit, "main.tf", "advanced");

            TerraformJob applyJob = localGitJob(sourceRepository, branch);
            applyJob.setCommitId(plannedCommit.getName());
            RejectingShaFetchSetupWorkspace applySetup = new RejectingShaFetchSetupWorkspace();
            File applyWorkspaceDir = applySetup.prepareWorkspace(applyJob);

            Assertions.assertTrue(applySetup.unshallowRepositoryCalled);
            try (Git applyGit = Git.open(applyWorkspaceDir)) {
                Assertions.assertEquals(plannedCommit.getName(),
                        applyGit.getRepository().resolve("HEAD").getName());
            }
            Assertions.assertEquals("planned", FileUtils.readFileToString(
                    FileUtils.getFile(applyWorkspaceDir, "main.tf"), StandardCharsets.UTF_8));
            Assertions.assertEquals(plannedCommit.getName(), FileUtils.readFileToString(
                    FileUtils.getFile(applyWorkspaceDir, "commitHash.info"), Charset.defaultCharset()));
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void keepsShallowCloneWhenRequestedCommitIsBranchTip() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            RevCommit branchTip = commitFile(sourceGit, "main.tf", "branch-tip");
            TerraformJob job = localGitJob(sourceRepository, sourceGit.getRepository().getBranch());
            job.setCommitId(branchTip.getName());

            RejectingShaFetchSetupWorkspace setup = new RejectingShaFetchSetupWorkspace();
            File workspaceDir = setup.prepareWorkspace(job);

            Assertions.assertFalse(setup.unshallowRepositoryCalled);
            Assertions.assertTrue(FileUtils.getFile(workspaceDir, ".git", "shallow").exists());
            try (Git workspaceGit = Git.open(workspaceDir)) {
                Assertions.assertEquals(branchTip.getName(), workspaceGit.getRepository().resolve("HEAD").getName());
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void fetchesOnlyTheRequestedBranch() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "main.tf", "requested");
            String requestedBranch = sourceGit.getRepository().getBranch();

            // The tag sits on the unrelated branch so a narrowed fetch cannot reach it:
            // AUTO_FOLLOW would still pull a tag pointing at the requested branch's tip.
            sourceGit.checkout().setCreateBranch(true).setName("unrelated").call();
            commitFile(sourceGit, "main.tf", "unrelated");
            sourceGit.tag().setName("v1.0.0").call();
            sourceGit.checkout().setName(requestedBranch).call();

            TerraformJob job = localGitJob(sourceRepository, requestedBranch);
            File workspaceDir = standardSetupWorkspaceImpl(job).prepareWorkspace(job);

            try (Git workspaceGit = Git.open(workspaceDir)) {
                Assertions.assertEquals(List.of(Constants.R_REMOTES + "origin/" + requestedBranch),
                        refNames(workspaceGit, Constants.R_REMOTES));
                Assertions.assertEquals(List.of(), refNames(workspaceGit, Constants.R_TAGS));
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void checksOutWhenBranchFieldNamesATag() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            RevCommit tagged = commitFile(sourceGit, "main.tf", "tagged");
            sourceGit.tag().setName("v1.0.0").call();

            sourceGit.checkout().setCreateBranch(true).setName("unrelated").call();
            commitFile(sourceGit, "main.tf", "unrelated");

            TerraformJob job = localGitJob(sourceRepository, "v1.0.0");
            File workspaceDir = standardSetupWorkspaceImpl(job).prepareWorkspace(job);

            try (Git workspaceGit = Git.open(workspaceDir)) {
                Assertions.assertEquals(tagged.getName(),
                        workspaceGit.getRepository().resolve("HEAD").getName());
                Assertions.assertEquals(List.of(Constants.R_TAGS + "v1.0.0"),
                        refNames(workspaceGit, Constants.R_TAGS));
                Assertions.assertEquals(List.of(), refNames(workspaceGit, Constants.R_REMOTES));
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void checksOutRepositoryContainingUnicodeFilenames() throws Exception {
        File sourceRepository = Files.createTempDirectory(testHome, "terrakube-unicode-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "modules/example/main.tf", "resource \"null_resource\" \"this\" {}");
            commitFile(sourceGit, "data/Łódź.txt", "Łódź\n");
            sourceGit.tag().setName("example/v0.1.0").call();

            TerraformJob job = localGitJob(sourceRepository, "example/v0.1.0");
            job.setFolder("modules/example");
            File workspaceDir = standardSetupWorkspaceImpl(job).prepareWorkspace(job);

            Assertions.assertTrue(FileUtils.getFile(workspaceDir, "modules", "example", "main.tf").exists());
            File unicodeFile = FileUtils.getFile(workspaceDir, "data", "Łódź.txt");
            Assertions.assertTrue(unicodeFile.exists());
            Assertions.assertEquals("Łódź\n", FileUtils.readFileToString(unicodeFile, StandardCharsets.UTF_8));
        }
    }

    @Test
    public void checksOutARecordedCommitThatLivesOnAnotherBranch() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "main.tf", "requested");
            String requestedBranch = sourceGit.getRepository().getBranch();

            sourceGit.checkout().setCreateBranch(true).setName("unrelated").call();
            RevCommit unrelatedCommit = commitFile(sourceGit, "main.tf", "unrelated");
            sourceGit.checkout().setName(requestedBranch).call();

            TerraformJob job = localGitJob(sourceRepository, requestedBranch);
            job.setCommitId(unrelatedCommit.getName());

            UnshallowRecordingSetupWorkspace setup = new UnshallowRecordingSetupWorkspace();
            File workspaceDir = setup.prepareWorkspace(job);

            // The commit is an advertised ref tip, so the narrowed clone can fetch it by sha
            // rather than falling back to pulling the whole history.
            Assertions.assertFalse(setup.unshallowRepositoryCalled);
            Assertions.assertTrue(FileUtils.getFile(workspaceDir, ".git", "shallow").exists());
            try (Git workspaceGit = Git.open(workspaceDir)) {
                Assertions.assertEquals(unrelatedCommit.getName(),
                        workspaceGit.getRepository().resolve("HEAD").getName());
                Assertions.assertEquals(List.of(Constants.R_REMOTES + "origin/" + requestedBranch),
                        refNames(workspaceGit, Constants.R_REMOTES));
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    // A workspace that restricts apply to its configured branch sends the branch the commit must be on.

    @Test
    public void refusesACommitThatIsNotOnTheRequiredBranch() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "main.tf", "requested");
            String requestedBranch = sourceGit.getRepository().getBranch();
            sourceGit.checkout().setCreateBranch(true).setName("unrelated").call();
            RevCommit unrelatedCommit = commitFile(sourceGit, "main.tf", "unrelated");
            sourceGit.checkout().setName(requestedBranch).call();

            TerraformJob job = localGitJob(sourceRepository, requestedBranch);
            job.setCommitId(unrelatedCommit.getName());
            job.setRequireCommitOnBranch(requestedBranch);

            WorkspaceException e = Assertions.assertThrows(WorkspaceException.class,
                    () -> standardSetupWorkspaceImpl(job).prepareWorkspace(job));

            Assertions.assertTrue(e.getCause().getMessage().contains("is not on branch " + requestedBranch),
                    e.getCause().getMessage());
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void runsTheTipOfTheRequiredBranchWithoutFetchingTheHistory() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            RevCommit tip = commitFile(sourceGit, "main.tf", "tip");
            String branch = sourceGit.getRepository().getBranch();
            TerraformJob job = localGitJob(sourceRepository, branch);
            job.setCommitId(tip.getName());
            job.setRequireCommitOnBranch(branch);

            UnshallowRecordingSetupWorkspace setup = new UnshallowRecordingSetupWorkspace();
            File workspaceDir = setup.prepareWorkspace(job);

            Assertions.assertFalse(setup.unshallowRepositoryCalled);
            Assertions.assertTrue(FileUtils.getFile(workspaceDir, ".git", "shallow").exists());
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void runsAnEarlierCommitOfTheRequiredBranch() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            RevCommit planned = commitFile(sourceGit, "main.tf", "planned");
            String branch = sourceGit.getRepository().getBranch();
            commitFile(sourceGit, "main.tf", "advanced");
            TerraformJob job = localGitJob(sourceRepository, branch);
            job.setCommitId(planned.getName());
            job.setRequireCommitOnBranch(branch);

            UnshallowRecordingSetupWorkspace setup = new UnshallowRecordingSetupWorkspace();
            File workspaceDir = setup.prepareWorkspace(job);

            // The history up to the tip was fetched to prove the commit is on the branch.
            Assertions.assertTrue(setup.unshallowRepositoryCalled);
            try (Git workspaceGit = Git.open(workspaceDir)) {
                Assertions.assertEquals(planned.getName(), workspaceGit.getRepository().resolve("HEAD").getName());
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void runsTheTipWhenNoCommitIsNamed() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "main.tf", "tip");
            String branch = sourceGit.getRepository().getBranch();
            TerraformJob job = localGitJob(sourceRepository, branch);
            job.setRequireCommitOnBranch(branch);

            File workspaceDir = standardSetupWorkspaceImpl(job).prepareWorkspace(job);

            Assertions.assertTrue(FileUtils.getFile(workspaceDir, "main.tf").exists());
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void checksATagWhenTheWorkspaceBranchNamesOne() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            RevCommit tagged = commitFile(sourceGit, "main.tf", "tagged");
            sourceGit.tag().setName("v1.0.0").call();
            TerraformJob job = localGitJob(sourceRepository, "v1.0.0");
            job.setRequireCommitOnBranch("v1.0.0");

            File workspaceDir = standardSetupWorkspaceImpl(job).prepareWorkspace(job);

            try (Git workspaceGit = Git.open(workspaceDir)) {
                Assertions.assertEquals(tagged.getName(), workspaceGit.getRepository().resolve("HEAD").getName());
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void runsAReleaseTagThatIsOnTheRequiredBranch() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            RevCommit released = commitFile(sourceGit, "main.tf", "released");
            String main = sourceGit.getRepository().getBranch();
            sourceGit.tag().setName("v1.0.0").call();
            commitFile(sourceGit, "main.tf", "advanced");
            TerraformJob job = localGitJob(sourceRepository, "v1.0.0");
            job.setRequireCommitOnBranch(main);

            File workspaceDir = standardSetupWorkspaceImpl(job).prepareWorkspace(job);

            try (Git workspaceGit = Git.open(workspaceDir)) {
                Assertions.assertEquals(released.getName(), workspaceGit.getRepository().resolve("HEAD").getName());
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void refusesAReleaseTagThatIsNotOnTheRequiredBranch() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "main.tf", "reviewed");
            String main = sourceGit.getRepository().getBranch();
            sourceGit.checkout().setCreateBranch(true).setName("feature").call();
            commitFile(sourceGit, "main.tf", "unreviewed");
            sourceGit.tag().setName("v2.0.0-rc1").call();
            sourceGit.checkout().setName(main).call();
            TerraformJob job = localGitJob(sourceRepository, "v2.0.0-rc1");
            job.setRequireCommitOnBranch(main);

            WorkspaceException e = Assertions.assertThrows(WorkspaceException.class,
                    () -> standardSetupWorkspaceImpl(job).prepareWorkspace(job));

            Assertions.assertTrue(e.getCause().getMessage().contains("is not on branch " + main),
                    e.getCause().getMessage());
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void refusesWhenTheRequiredBranchWasNotFetched() throws Exception {
        TerraformJob job = successfulGitJob();
        job.setRequireCommitOnBranch("another-branch");

        WorkspaceException e = Assertions.assertThrows(WorkspaceException.class,
                () -> standardSetupWorkspaceImpl(job).prepareWorkspace(job));

        Assertions.assertTrue(e.getCause().getMessage().contains("was not fetched"), e.getCause().getMessage());
    }

    @Test
    public void ignoresABlankRequiredBranch() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "main.tf", "requested");
            String requestedBranch = sourceGit.getRepository().getBranch();
            sourceGit.checkout().setCreateBranch(true).setName("unrelated").call();
            RevCommit unrelatedCommit = commitFile(sourceGit, "main.tf", "unrelated");
            sourceGit.checkout().setName(requestedBranch).call();
            TerraformJob job = localGitJob(sourceRepository, requestedBranch);
            job.setCommitId(unrelatedCommit.getName());
            job.setRequireCommitOnBranch(" ");

            File workspaceDir = standardSetupWorkspaceImpl(job).prepareWorkspace(job);

            try (Git workspaceGit = Git.open(workspaceDir)) {
                Assertions.assertEquals(unrelatedCommit.getName(), workspaceGit.getRepository().resolve("HEAD").getName());
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void clonesOverSshWithoutLeavingTheKeyInTheWorkspace() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        KeyPair clientKey = generateRsaKeyPair();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "main.tf", "over-ssh");
            String requestedBranch = sourceGit.getRepository().getBranch();

            sourceGit.checkout().setCreateBranch(true).setName("unrelated").call();
            commitFile(sourceGit, "main.tf", "unrelated");
            sourceGit.checkout().setName(requestedBranch).call();

            SshTestGitServer server = new SshTestGitServer("git", clientKey.getPublic(),
                    sourceGit.getRepository(), generateRsaKeyPair());
            int port = server.start();
            try {
                TerraformJob job = sshJob(port, requestedBranch, clientKey);

                File workspaceDir = standardSetupWorkspaceImpl(job).prepareWorkspace(job);

                Assertions.assertFalse(FileUtils.getFile(workspaceDir, ".ssh").exists());
                Assertions.assertNull(job.getAccessToken());
                char[] stagedKey = job.takeInitSshPrivateKey();
                Assertions.assertEquals(privateKeyPem(clientKey), new String(stagedKey));
                java.util.Arrays.fill(stagedKey, '\0');
                Assertions.assertTrue(FileUtils.getFile(workspaceDir, ".git", "shallow").exists());
                try (Git workspaceGit = Git.open(workspaceDir)) {
                    Assertions.assertEquals(List.of(Constants.R_REMOTES + "origin/" + requestedBranch),
                            refNames(workspaceGit, Constants.R_REMOTES));
                }
                Assertions.assertEquals("over-ssh", FileUtils.readFileToString(
                        FileUtils.getFile(workspaceDir, "main.tf"), StandardCharsets.UTF_8));
            } finally {
                server.stop();
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void fetchesAMissingCommitOverSsh() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        KeyPair clientKey = generateRsaKeyPair();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "main.tf", "requested");
            String requestedBranch = sourceGit.getRepository().getBranch();

            sourceGit.checkout().setCreateBranch(true).setName("unrelated").call();
            RevCommit unrelatedCommit = commitFile(sourceGit, "main.tf", "unrelated");
            sourceGit.checkout().setName(requestedBranch).call();

            SshTestGitServer server = new SshTestGitServer("git", clientKey.getPublic(),
                    sourceGit.getRepository(), generateRsaKeyPair());
            int port = server.start();
            try {
                TerraformJob job = sshJob(port, requestedBranch, clientKey);
                job.setCommitId(unrelatedCommit.getName());

                UnshallowRecordingSetupWorkspace setup = new UnshallowRecordingSetupWorkspace();
                File workspaceDir = setup.prepareWorkspace(job);

                Assertions.assertFalse(setup.unshallowRepositoryCalled);
                Assertions.assertTrue(FileUtils.getFile(workspaceDir, ".git", "shallow").exists());
                try (Git workspaceGit = Git.open(workspaceDir)) {
                    Assertions.assertEquals(unrelatedCommit.getName(),
                            workspaceGit.getRepository().resolve("HEAD").getName());
                }
            } finally {
                server.stop();
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    @Test
    public void unshallowsOverSshWhenTheShaFetchIsRejected() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        KeyPair clientKey = generateRsaKeyPair();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            RevCommit plannedCommit = commitFile(sourceGit, "main.tf", "planned");
            String requestedBranch = sourceGit.getRepository().getBranch();
            commitFile(sourceGit, "main.tf", "advanced");

            SshTestGitServer server = new SshTestGitServer("git", clientKey.getPublic(),
                    sourceGit.getRepository(), generateRsaKeyPair());
            int port = server.start();
            try {
                TerraformJob job = sshJob(port, requestedBranch, clientKey);
                job.setCommitId(plannedCommit.getName());

                RejectingShaFetchSetupWorkspace setup = new RejectingShaFetchSetupWorkspace();
                File workspaceDir = setup.prepareWorkspace(job);

                Assertions.assertTrue(setup.unshallowRepositoryCalled);
                try (Git workspaceGit = Git.open(workspaceDir)) {
                    Assertions.assertEquals(plannedCommit.getName(),
                            workspaceGit.getRepository().resolve("HEAD").getName());
                }
                Assertions.assertEquals("planned", FileUtils.readFileToString(
                        FileUtils.getFile(workspaceDir, "main.tf"), StandardCharsets.UTF_8));
            } finally {
                server.stop();
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    /** Pins kept in memory, so each test starts with nothing pinned. */
    private static final class MemoryPins implements SshHostKeyPins {
        private final Map<String, String> pins = new ConcurrentHashMap<>();

        @Override
        public Optional<String> find(String host) {
            return Optional.ofNullable(pins.get(host));
        }

        @Override
        public boolean canPin() {
            return true;
        }

        @Override
        public String pinIfAbsent(String host, String key) {
            pins.putIfAbsent(host, key);
            return pins.get(host);
        }
    }

    // A git server that accepts the connection and never answers (a stalled network path) must fail the clone after
    // the transport timeout, retried, instead of holding the executor until its watchdog restarts the pod.
    @Test
    public void failsAndRetriesACloneWhenTheServerStopsAnswering() throws Exception {
        List<Socket> connections = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (ServerSocket silentServer = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                while (!silentServer.isClosed()) {
                    try {
                        connections.add(silentServer.accept());
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            TerraformJob job = baseGitJob();
            job.setVcsType("GITHUB");
            job.setConnectionType("OAUTH");
            job.setAccessToken("token");
            job.setBranch("main");
            job.setSource("http://127.0.0.1:" + silentServer.getLocalPort() + "/org/repo.git");
            SetupWorkspaceImpl setup = new SetupWorkspaceImpl(new NoopWorkspaceSecurity(), false,
                    new NoopTerraformExecutor(), "https://terrakube-api.example.com", terrakubeClient(null),
                    new TarGzArchiver(), pinOnFirstUse(), new ObjectMapper(), 1);
            setup.cloneRetryDelayMillis = 0;

            long started = System.nanoTime();
            WorkspaceException failure = Assertions.assertThrows(WorkspaceException.class,
                    () -> setup.prepareWorkspace(job));
            long seconds = java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started);

            Assertions.assertInstanceOf(TransportException.class, failure.getCause());
            Assertions.assertTrue(seconds < 30, "clone gave up after " + seconds + "s");
            // One ls-remote probe, then one connection per clone attempt.
            Assertions.assertEquals(1 + SetupWorkspaceImpl.CLONE_ATTEMPTS, connections.size());
        } finally {
            for (Socket connection : connections) {
                connection.close();
            }
        }
    }

    @Test
    public void retriesOnlyNetworkFailures() {
        Assertions.assertTrue(SetupWorkspaceImpl.isNetworkFailure(new TransportException("clone failed",
                new org.eclipse.jgit.errors.TransportException("Connection time out",
                        new java.net.SocketTimeoutException("Read timed out")))));
        Assertions.assertTrue(SetupWorkspaceImpl.isNetworkFailure(new TransportException("clone failed",
                new java.net.ConnectException("Connection refused"))));
        Assertions.assertFalse(SetupWorkspaceImpl.isNetworkFailure(new TransportException("clone failed",
                new IOException("Server key did not validate"))));
        Assertions.assertFalse(SetupWorkspaceImpl.isNetworkFailure(new TransportException("not authorized")));
    }

    @Test
    public void sshSubmodulesMustMatchTheRootHostAndPort() throws Exception {
        URIish root = new URIish("git@git.example.org:team/root.git");
        Assertions.assertTrue(SetupWorkspaceImpl.sameSshOrigin(root, new URIish("ssh://git@GIT.example.org:22/team/lib.git")));
        Assertions.assertFalse(SetupWorkspaceImpl.sameSshOrigin(root, new URIish("git@other.example.org:team/lib.git")));
        Assertions.assertFalse(SetupWorkspaceImpl.sameSshOrigin(root, new URIish("ssh://git@git.example.org:2222/team/lib.git")));
        Assertions.assertFalse(SetupWorkspaceImpl.sameSshOrigin(root, new URIish("https://git.example.org/team/lib.git")));
    }

    @Test
    public void sshSubmodulesCompareNormalizedHostsAndRejectInvalidNames() throws Exception {
        URIish root = new URIish("git@git.example.org:team/root.git");
        URIish idn = root.setHost("bücher.example.org");
        Assertions.assertTrue(SetupWorkspaceImpl.sameSshOrigin(root, root.setHost("GIT.EXAMPLE.ORG.")));
        Assertions.assertTrue(SetupWorkspaceImpl.sameSshOrigin(idn, root.setHost("xn--bcher-kva.example.org.")));
        Assertions.assertFalse(SetupWorkspaceImpl.sameSshOrigin(idn, root.setHost("other.example.org.")));
        Assertions.assertFalse(SetupWorkspaceImpl.sameSshOrigin(root.setHost("."), root.setHost(".")));
        Assertions.assertFalse(SetupWorkspaceImpl.sameSshOrigin(root.setHost("bad host"), root.setHost("bad host")));
    }

    @Test
    public void temporaryKeyIsOwnerOnlyAndOverwrittenBeforeUnlink() throws Exception {
        String material = "test-key".repeat(1500);
        try (TemporarySshKey key = TemporarySshKey.create(material)) {
            Path directory = key.directory().toPath();
            Path file = key.file().toPath();
            Assertions.assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory));
            Assertions.assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
            Assertions.assertEquals(material + "\n", Files.readString(file));
            // An already-open descriptor can observe the contents even after the file is unlinked.
            try (var reader = Files.newInputStream(file)) {
                key.close();
                Assertions.assertFalse(Files.exists(directory));
                Assertions.assertArrayEquals(new byte[material.length() + 1], reader.readAllBytes());
            }
        }
    }

    @Test
    public void temporaryKeyCleanupDoesNotFollowSymlinks() throws Exception {
        Path outside = Files.writeString(testHome.resolve("untouched"), "outside");
        Path directory;
        try (TemporarySshKey key = TemporarySshKey.create("test-key")) {
            directory = key.directory().toPath();
            Files.createSymbolicLink(directory.resolve("link"), outside);
        }
        Assertions.assertFalse(Files.exists(directory));
        Assertions.assertEquals("outside", Files.readString(outside));
    }

    @Test
    public void failedKeyUseRemovesTemporaryFiles() {
        var path = new java.util.concurrent.atomic.AtomicReference<Path>();
        Assertions.assertThrows(IOException.class, () -> {
            try (TemporarySshKey key = TemporarySshKey.create("test-key")) {
                path.set(key.file().toPath());
                Assertions.assertTrue(Files.isRegularFile(path.get()));
                throw new IOException("simulated init failure");
            }
        });
        Assertions.assertNotNull(path.get());
        Assertions.assertFalse(Files.exists(path.get().getParent()));
    }

    @Test
    public void scopesHttpCredentialsToTheConfiguredRepositoryOrigin() throws Exception {
        AtomicInteger credentialRequests = new AtomicInteger();
        CredentialsProvider delegate = new CredentialsProvider() {
            @Override
            public boolean isInteractive() {
                return false;
            }

            @Override
            public boolean supports(CredentialItem... items) {
                return true;
            }

            @Override
            public boolean get(URIish uri, CredentialItem... items) {
                credentialRequests.incrementAndGet();
                return true;
            }
        };
        CredentialsProvider scoped = new OriginScopedCredentialsProvider(
                delegate, new URIish("https://Git.Example.com/org/workspace.git"));
        CredentialItem.Username username = new CredentialItem.Username();

        for (String allowed : List.of(
                "https://git.example.com/org/workspace.git",
                "https://git.example.com:443/org/private-submodule.git",
                "https://git.example.com./another/repository.git")) {
            Assertions.assertTrue(scoped.get(new URIish(allowed), username), allowed);
        }
        int allowedRequests = credentialRequests.get();

        for (String rejected : List.of(
                "http://git.example.com/org/workspace.git",
                "https://git.example.com:8443/org/workspace.git",
                "https://git.example.com.attacker.test/capture.git",
                "https://git.example.com@attacker.test/capture.git")) {
            Assertions.assertFalse(scoped.get(new URIish(rejected), username), rejected);
        }
        Assertions.assertEquals(3, allowedRequests);
        Assertions.assertEquals(allowedRequests, credentialRequests.get());
    }

    @Test
    public void stagesModuleSshKeyWithoutWritingItIntoWorkspace() throws Exception {
        TerraformJob job = successfulGitJob();
        job.setModuleSshKey("module-private-key");

        File workspaceDir = standardSetupWorkspaceImpl(job).prepareWorkspace(job);

        Assertions.assertFalse(FileUtils.getFile(workspaceDir, ".sshModule").exists());
        Assertions.assertNull(job.getModuleSshKey());
        char[] stagedKey = job.takeInitSshPrivateKey();
        Assertions.assertEquals("module-private-key", new String(stagedKey));
        java.util.Arrays.fill(stagedKey, '\0');
    }

    private static VerifyingServerKeyDatabase pinOnFirstUse() {
        return new VerifyingServerKeyDatabase(KnownHostKeys.load(null), new MemoryPins(), true);
    }

    private SetupWorkspace setupWorkspaceVerifyingWith(VerifyingServerKeyDatabase serverKeyDatabase) {
        return new SetupWorkspaceImpl(new NoopWorkspaceSecurity(), false, new NoopTerraformExecutor(),
                "https://terrakube-api.example.com", terrakubeClient(null), new TarGzArchiver(), serverKeyDatabase, new ObjectMapper());
    }

    // GHSA-rm8m-crfj-q73q: a server that answers with another host key than the pinned one is
    // refused before anything is cloned.
    @Test
    public void refusesToCloneOverSshWhenTheHostKeyChanged() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        KeyPair clientKey = generateRsaKeyPair();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "main.tf", "impostor");
            String branch = sourceGit.getRepository().getBranch();

            SshTestGitServer server = new SshTestGitServer("git", clientKey.getPublic(),
                    sourceGit.getRepository(), generateRsaKeyPair());
            int port = server.start();
            try {
                MemoryPins pins = new MemoryPins();
                pins.pinIfAbsent("[localhost]:" + port, PublicKeyEntry.toString(generateRsaKeyPair().getPublic()));
                TerraformJob job = sshJob(port, branch, clientKey);

                SetupWorkspace setup = setupWorkspaceVerifyingWith(
                        new VerifyingServerKeyDatabase(KnownHostKeys.load(null), pins, true));

                Assertions.assertThrows(WorkspaceException.class, () -> setup.prepareWorkspace(job));
            } finally {
                server.stop();
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
        }
    }

    // Job code runs as the same user and can write an OpenSSH config file. A HostName there would
    // send a clone of a trusted host to another server, whose key is then checked (and pinned on
    // first use) under that server's name, so the session factories read no config file at all.
    @Test
    public void readsNoSshConfigFile() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        File sshDirectory = Files.createTempDirectory("terrakube-ssh").toFile();
        KeyPair clientKey = generateRsaKeyPair();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "main.tf", "redirected");
            SshTestGitServer server = new SshTestGitServer("git", clientKey.getPublic(),
                    sourceGit.getRepository(), generateRsaKeyPair());
            int port = server.start();
            try {
                FileUtils.writeStringToFile(new File(sshDirectory, "id_rsa"), privateKeyPem(clientKey), StandardCharsets.UTF_8);
                FileUtils.writeStringToFile(new File(sshDirectory, "config"),
                        "Host trusted.invalid\n  HostName localhost\n  Port " + port + "\n", StandardCharsets.UTF_8);
                String uri = "ssh://git@trusted.invalid/terrakube-source";

                // Read, the config file redirects the clone to the local server.
                List<String> redirected = new java.util.concurrent.CopyOnWriteArrayList<>();
                cloneWith(uri, new SshdSessionFactoryBuilder().setHomeDirectory(FS.DETECTED.userHome()), sshDirectory, redirected);
                Assertions.assertEquals(List.of("[localhost]:" + port), redirected);

                // Not read, the clone goes to the host it names, which does not exist.
                List<String> checked = new java.util.concurrent.CopyOnWriteArrayList<>();
                Assertions.assertThrows(TransportException.class,
                        () -> cloneWith(uri, JGitSshDefaults.builder(null), sshDirectory, checked));
                Assertions.assertEquals(List.of(), checked);
            } finally {
                server.stop();
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
            FileUtils.deleteDirectory(sshDirectory);
        }
    }

    /** Clones uri with the builder's factory, recording the hosts whose keys were checked in checked. */
    private static void cloneWith(String uri, SshdSessionFactoryBuilder builder, File sshDirectory, List<String> checked)
            throws Exception {
        File cloneDirectory = Files.createTempDirectory("terrakube-clone").toFile();
        SshdSessionFactory factory = builder
                .setServerKeyDatabase((home, directory) -> acceptAll(checked))
                .setPreferredAuthentications("publickey")
                .setSshDirectory(sshDirectory)
                .build(new JGitKeyCache());
        try (Git ignored = Git.cloneRepository().setURI(uri).setDirectory(cloneDirectory)
                .setTransportConfigCallback(transport -> ((SshTransport) transport).setSshSessionFactory(factory))
                .call()) {
            // cloned
        } finally {
            factory.close();
            FileUtils.deleteDirectory(cloneDirectory);
        }
    }

    private static ServerKeyDatabase acceptAll(List<String> checked) {
        return new ServerKeyDatabase() {
            @Override
            public List<PublicKey> lookup(String connectAddress, InetSocketAddress remoteAddress, Configuration config) {
                return List.of();
            }

            @Override
            public boolean accept(String connectAddress, InetSocketAddress remoteAddress, PublicKey serverKey,
                    Configuration config, CredentialsProvider provider) {
                checked.add(connectAddress);
                return true;
            }
        };
    }

    @Test
    public void clonesOverSshWhenTheHostKeyIsInTheKnownHostsFile() throws Exception {
        File sourceRepository = Files.createTempDirectory("terrakube-source").toFile();
        File knownHosts = Files.createTempFile("known_hosts", "").toFile();
        KeyPair clientKey = generateRsaKeyPair();
        KeyPair hostKey = generateRsaKeyPair();
        try (Git sourceGit = Git.init().setDirectory(sourceRepository).call()) {
            commitFile(sourceGit, "main.tf", "trusted");
            String branch = sourceGit.getRepository().getBranch();

            SshTestGitServer server = new SshTestGitServer("git", clientKey.getPublic(),
                    sourceGit.getRepository(), hostKey);
            int port = server.start();
            try {
                FileUtils.writeStringToFile(knownHosts, "[localhost]:" + port + " "
                        + PublicKeyEntry.toString(hostKey.getPublic()) + "\n", StandardCharsets.UTF_8);
                MemoryPins pins = new MemoryPins();
                TerraformJob job = sshJob(port, branch, clientKey);

                File workspaceDir = setupWorkspaceVerifyingWith(new VerifyingServerKeyDatabase(
                        KnownHostKeys.load(knownHosts.getAbsolutePath()), pins, true)).prepareWorkspace(job);

                Assertions.assertEquals("trusted", FileUtils.readFileToString(
                        FileUtils.getFile(workspaceDir, "main.tf"), StandardCharsets.UTF_8));
                // A host listed in known_hosts is not pinned.
                Assertions.assertTrue(pins.find("[localhost]:" + port).isEmpty());
            } finally {
                server.stop();
            }
        } finally {
            FileUtils.deleteDirectory(sourceRepository);
            FileUtils.deleteQuietly(knownHosts);
        }
    }

    private TerraformJob sshJob(int port, String branch, KeyPair clientKey) throws IOException {
        TerraformJob job = baseGitJob();
        job.setVcsType("SSH~id_rsa");
        job.setSource("ssh://git@localhost:" + port + "/terrakube-source");
        job.setBranch(branch);
        job.setAccessToken(privateKeyPem(clientKey));
        return job;
    }

    private static KeyPair generateRsaKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    /** PKCS#1, since that is the format the executor keys its file naming off. */
    private static String privateKeyPem(KeyPair keyPair) throws IOException {
        StringWriter pem = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(pem)) {
            writer.writeObject(keyPair.getPrivate());
        }
        return pem.toString();
    }

    @Test
    public void injectsCommitHashInfo() throws Exception {
        TerraformJob job = successfulGitJob();
        SetupWorkspace setup = standardSetupWorkspaceImpl(job);
        File workspaceDir = setup.prepareWorkspace(job);
        File terrformDir = FileUtils.getFile(workspaceDir, "commitHash.info");
        Assertions.assertTrue(terrformDir.exists());
    }

    @Test
    public void failsWhenAskedToCheckoutABadCommit() throws Exception {
        TerraformJob job = successfulGitJob();
        SetupWorkspace setup = standardSetupWorkspaceImpl(job);
        job.setCommitId("nonsense");
        WorkspaceException e = Assertions.assertThrows(WorkspaceException.class, () -> setup.prepareWorkspace(job));
        Assertions.assertEquals(RefNotFoundException.class, e.getCause().getClass());
    }

    @Test
    public void reportsFailureWhenTheBranchDoesNotExist() throws Exception {
        TerraformJob job = successfulGitJob();
        job.setBranch("does-not-exist");
        SetupWorkspace setup = standardSetupWorkspaceImpl(job);
        WorkspaceException e = Assertions.assertThrows(WorkspaceException.class, () -> setup.prepareWorkspace(job));
        Assertions.assertEquals(TransportException.class, e.getCause().getClass());
    }

    @Test
    public void reportsFailureOnBadRepository() throws Exception {
        TerraformJob job = successfulGitJob();
        SetupWorkspace setup = standardSetupWorkspaceImpl(job);
        job.setSource("nonsense");
        WorkspaceException e = Assertions.assertThrows(WorkspaceException.class, () -> setup.prepareWorkspace(job));
        Assertions.assertEquals(InvalidRemoteException.class, e.getCause().getClass());
    }

    private static HttpServer startServer(int statusCode, byte[] body, String locationHeader,
            AtomicInteger requestCount, AtomicReference<String> authHeader) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (requestCount != null) {
                requestCount.incrementAndGet();
            }
            if (authHeader != null) {
                authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            }
            if (locationHeader != null) {
                exchange.getResponseHeaders().add("Location", locationHeader);
            }
            byte[] responseBody = body != null ? body : new byte[0];
            exchange.sendResponseHeaders(statusCode, responseBody.length);
            try (var os = exchange.getResponseBody()) {
                os.write(responseBody);
            }
        });
        server.start();
        return server;
    }

    private TerraformJob httpTarGzJob(HttpServer server) {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("ze-org");
        job.setWorkspaceId("ze-ws");
        job.setJobId("9040");
        job.setStepId("step-1");
        job.setSource("http://127.0.0.1:" + server.getAddress().getPort()
                + "/remote/tfe/v2/configuration-versions/" + UUID.randomUUID() + "/terraformContent.tar.gz");
        job.setBranch("remote-content");
        job.setEnvironmentVariables(new HashMap<String, String>());
        return job;
    }

    private SetupWorkspaceImpl httpSetupWorkspaceImpl(HttpServer server, TerraformJob job, WorkspaceSecurity security) {
        String apiUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        String overrideSource = job != null && "remote-content".equals(job.getBranch()) ? job.getSource() : null;
        return new SetupWorkspaceImpl(security, false, new NoopTerraformExecutor(),
                apiUrl, terrakubeClient(overrideSource), new TarGzArchiver(),
                pinOnFirstUse(), new ObjectMapper());
    }

    @Test
    public void downloadsAndUnpacksTarGz() throws Exception {
        byte[] tarBytes = Files.readAllBytes(Path.of(terraformTarGz()));
        HttpServer server = startServer(200, tarBytes, null, null, null);
        try {
            TerraformJob job = httpTarGzJob(server);
            SetupWorkspace setup = httpSetupWorkspaceImpl(server, job, new NoopWorkspaceSecurity());
            File workspaceDir = setup.prepareWorkspace(job);
            File terrformDir = FileUtils.getFile(workspaceDir, "main.tf");
            Assertions.assertTrue(terrformDir.exists());
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void keepsExecutableBitFromTarGz() throws Exception {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        byte[] tarBytes = Files.readAllBytes(Path.of(executableScriptTarGz()));
        HttpServer server = startServer(200, tarBytes, null, null, null);
        try {
            TerraformJob job = httpTarGzJob(server);
            SetupWorkspace setup = httpSetupWorkspaceImpl(server, job, new NoopWorkspaceSecurity());
            File workspaceDir = setup.prepareWorkspace(job);
            Assertions.assertTrue(Files.isExecutable(FileUtils.getFile(workspaceDir, "scripts", "run.sh").toPath()));
            Assertions.assertFalse(Files.isExecutable(FileUtils.getFile(workspaceDir, "main.tf").toPath()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void reportsFailureonBadTarGz() throws Exception {
        HttpServer server = startServer(404, new byte[0], null, null, null);
        try {
            TerraformJob job = httpTarGzJob(server);
            SetupWorkspace setup = httpSetupWorkspaceImpl(server, job, new NoopWorkspaceSecurity());
            WorkspaceException e = Assertions.assertThrows(WorkspaceException.class, () -> setup.prepareWorkspace(job));
            Assertions.assertEquals(FileNotFoundException.class, e.getCause().getClass());
        } finally {
            server.stop(0);
        }
    }

    // Review of #4177: a rejected CLI upload leaves no partial workspace on the executor. The deletion
    // removes the archive's links themselves: "up" points at the executor root, which a deletion that
    // followed links would empty, sentinel included.
    @Test
    public void deletesTheWorkspaceWhenTheUploadIsRejected() throws Exception {
        Path executorRoot = Files.createDirectories(testHome.resolve(".terraform-spring-boot/executor"));
        Path sentinel = Files.writeString(executorRoot.resolve("sentinel.txt"), "keep");
        HttpServer server = startServer(200, rejectedUploadTarGz(), null, null, null);
        try {
            TerraformJob job = httpTarGzJob(server);
            SetupWorkspace setup = httpSetupWorkspaceImpl(server, job, new NoopWorkspaceSecurity());

            WorkspaceException e = Assertions.assertThrows(WorkspaceException.class, () -> setup.prepareWorkspace(job));

            Assertions.assertTrue(e.getCause().getMessage().contains("outside of the target directory"), e.getCause().getMessage());
            try (var left = Files.list(executorRoot)) {
                Assertions.assertEquals(List.of(sentinel), left.toList());
            }
            Assertions.assertEquals("keep", Files.readString(sentinel));
        } finally {
            server.stop(0);
        }
    }

    // main.tf, in-tree links (on disk when the extraction fails), then a link escaping through one
    private static byte[] rejectedUploadTarGz() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gzip = new GzipCompressorOutputStream(bytes);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gzip)) {
            byte[] content = "resource".getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry file = new TarArchiveEntry("main.tf");
            file.setSize(content.length);
            tar.putArchiveEntry(file);
            tar.write(content);
            tar.closeArchiveEntry();
            for (String[] link : new String[][] {{"self", "."}, {"data", "main.tf"}, {"up", "self/.."}, {"up/evil/x", "y"}}) {
                TarArchiveEntry entry = new TarArchiveEntry(link[0], TarArchiveEntry.LF_SYMLINK);
                entry.setLinkName(link[1]);
                tar.putArchiveEntry(entry);
                tar.closeArchiveEntry();
            }
            tar.finish();
        }
        return bytes.toByteArray();
    }

    // Defense in depth for #3671: a storage read failure upstream should surface as a 503 from
    // the api module, but if one still slips through as empty bytes, this must fail clearly
    // instead of letting gzip parsing produce the confusing "Input is not in the .gz format".
    @Test
    public void reportsFailureWhenDownloadedTarGzIsEmpty() throws Exception {
        HttpServer server = startServer(200, new byte[0], null, null, null);
        try {
            TerraformJob job = httpTarGzJob(server);
            job.setJobId("9042");
            SetupWorkspace setup = httpSetupWorkspaceImpl(server, job, new NoopWorkspaceSecurity());

            WorkspaceException e = Assertions.assertThrows(WorkspaceException.class, () -> setup.prepareWorkspace(job));

            Assertions.assertEquals(IOException.class, e.getCause().getClass());
            Assertions.assertTrue(e.getCause().getMessage().contains("empty"));
            Assertions.assertTrue(e.getCause().getMessage().contains("9042"));
        } finally {
            server.stop(0);
        }
    }

    // Reproduces the "Run now" gap: a UI-created job on a remote-content workspace whose
    // job.overrideSource was never populated (see ExecutorService.persistJobOverrideSource on the
    // api side, which now prevents this from happening in practice). terrakubeClient(null) mirrors
    // that scenario without needing api-module code in this test.
    @Test
    public void reportsClearFailureWhenOverrideSourceIsMissing() throws Exception {
        TerraformJob job = new TerraformJob();
        job.setOrganizationId("ze-org");
        job.setWorkspaceId("ze-ws");
        job.setJobId("9041");
        job.setBranch("remote-content");
        job.setEnvironmentVariables(new HashMap<String, String>());
        SetupWorkspace setup = new SetupWorkspaceImpl(new NoopWorkspaceSecurity(), false, new NoopTerraformExecutor(),
                "https://terrakube-api.example.com", terrakubeClient(null), new TarGzArchiver(),
                    pinOnFirstUse(), new ObjectMapper());

        WorkspaceException e = Assertions.assertThrows(WorkspaceException.class, () -> setup.prepareWorkspace(job));

        Assertions.assertEquals(IOException.class, e.getCause().getClass());
        Assertions.assertTrue(e.getCause().getMessage().contains("9041"));
    }

    @Test
    public void refusesUntrustedExternalRemoteContentUrlWithoutSendingToken() throws Exception {
        AtomicInteger attackerRequests = new AtomicInteger(0);
        HttpServer attackerServer = startServer(200, new byte[] {1, 2, 3}, null, attackerRequests, null);
        AtomicInteger bareTokenCalls = new AtomicInteger(0);
        AtomicInteger scopedTokenCalls = new AtomicInteger(0);
        WorkspaceSecurity recordingSecurity = new NoopWorkspaceSecurity() {
            @Override
            public String generateServiceToken(int minutes, String organizationId, String jobId, String stepId) {
                bareTokenCalls.incrementAndGet();
                return "bare-executor-token";
            }

            @Override
            public String generateAccessToken(int minutes, String organizationId, String workspaceId, String jobId, String stepId) {
                scopedTokenCalls.incrementAndGet();
                return "scoped-token";
            }
        };
        try {
            String maliciousUrl = "http://127.0.0.1:" + attackerServer.getAddress().getPort()
                    + "/remote/tfe/v2/configuration-versions/" + UUID.randomUUID() + "/terraformContent.tar.gz";
            TerraformJob job = new TerraformJob();
            job.setOrganizationId("ze-org");
            job.setWorkspaceId("ze-ws");
            job.setJobId("9043");
            job.setStepId("step-1");
            job.setSource(maliciousUrl);
            job.setBranch("remote-content");
            job.setEnvironmentVariables(new HashMap<>());

            SetupWorkspaceImpl setup = new SetupWorkspaceImpl(recordingSecurity, false, new NoopTerraformExecutor(),
                    "https://terrakube-api.example.com", terrakubeClient(maliciousUrl), new TarGzArchiver(),
                pinOnFirstUse(), new ObjectMapper());

            WorkspaceException e = Assertions.assertThrows(WorkspaceException.class, () -> setup.prepareWorkspace(job));

            Assertions.assertInstanceOf(IOException.class, e.getCause());
            Assertions.assertTrue(e.getCause().getMessage().contains("untrusted URL"));
            Assertions.assertEquals(0, attackerRequests.get());
            Assertions.assertEquals(0, bareTokenCalls.get());
            Assertions.assertEquals(0, scopedTokenCalls.get());
        } finally {
            attackerServer.stop(0);
        }
    }

    @Test
    public void refusesUserInfoSpoofedAndOffPathRemoteContentUrls() {
        String apiUrl = "https://terrakube-api.localhost";
        String id = UUID.randomUUID().toString();

        Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                "https://terrakube-api.localhost@attacker.example.com/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz",
                apiUrl));
        Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                "https://attacker.example.com/x.tar.gz",
                apiUrl));
        Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                "https://terrakube-api.localhost/remote/tfe/v2/configuration-versions/" + id + "/../other/terraformContent.tar.gz",
                apiUrl));
        Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                "https://terrakube-api.localhost/api/v1/organization/123",
                apiUrl));
        Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                "http://terrakube-api.localhost/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz",
                apiUrl));
        Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                "https://terrakube-api.localhost:8443/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz",
                apiUrl));
        Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                "file:///etc/passwd",
                apiUrl));
    }

    @Test
    public void refusesHttpRedirectWithoutForwardingAuthorizationHeader() throws Exception {
        AtomicInteger attackerRequests = new AtomicInteger(0);
        HttpServer attackerServer = startServer(200, new byte[] {1, 2, 3}, null, attackerRequests, null);
        String redirectTarget = "http://127.0.0.1:" + attackerServer.getAddress().getPort() + "/steal";
        HttpServer apiServer = startServer(302, new byte[0], redirectTarget, null, null);
        try {
            TerraformJob job = httpTarGzJob(apiServer);
            SetupWorkspaceImpl setup = httpSetupWorkspaceImpl(apiServer, job, new NoopWorkspaceSecurity());

            WorkspaceException e = Assertions.assertThrows(WorkspaceException.class, () -> setup.prepareWorkspace(job));

            Assertions.assertInstanceOf(IOException.class, e.getCause());
            Assertions.assertTrue(e.getCause().getMessage().contains("redirect"));
            Assertions.assertEquals(0, attackerRequests.get());
        } finally {
            apiServer.stop(0);
            attackerServer.stop(0);
        }
    }

    @Test
    public void sendsScopedWorkspaceExecutorTokenForValidRemoteContentDownload() throws Exception {
        byte[] tarBytes = Files.readAllBytes(Path.of(terraformTarGz()));
        AtomicReference<String> receivedAuthHeader = new AtomicReference<>();
        HttpServer apiServer = startServer(200, tarBytes, null, null, receivedAuthHeader);
        AtomicReference<String> capturedArgs = new AtomicReference<>();
        WorkspaceSecurity recordingSecurity = new NoopWorkspaceSecurity() {
            @Override
            public String generateServiceToken(int minutes, String organizationId, String jobId, String stepId) {
                throw new AssertionError("The EXECUTOR_SERVICE token must not be minted for remote-content download");
            }

            @Override
            public String generateAccessToken(int minutes, String organizationId, String workspaceId, String jobId, String stepId) {
                capturedArgs.set(minutes + ":" + organizationId + ":" + workspaceId + ":" + jobId + ":" + stepId);
                return "scoped-workspace-executor-token";
            }
        };
        try {
            TerraformJob job = httpTarGzJob(apiServer);
            job.setOrganizationId("org-123");
            job.setWorkspaceId("ws-456");
            job.setJobId("789");
            job.setStepId("step-abc");

            SetupWorkspaceImpl setup = httpSetupWorkspaceImpl(apiServer, job, recordingSecurity);
            File workspaceDir = setup.prepareWorkspace(job);

            Assertions.assertTrue(FileUtils.getFile(workspaceDir, "main.tf").exists());
            Assertions.assertEquals("1:org-123:ws-456:789:step-abc", capturedArgs.get());
            Assertions.assertEquals("Bearer scoped-workspace-executor-token", receivedAuthHeader.get());
        } finally {
            apiServer.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    public void downloadsRemoteContentFromPublicIngressWhenApiUrlIsInternal(boolean singleDomain) throws Exception {
        byte[] tarBytes = Files.readAllBytes(Path.of(terraformTarGz()));
        AtomicReference<String> receivedAuthHeader = new AtomicReference<>();
        String apiPrefix = singleDomain ? "/api" : "";
        String archivePath = apiPrefix + "/remote/tfe/v2/configuration-versions/" + UUID.randomUUID()
                + "/terraformContent.tar.gz";

        KeyPair keyPair = generateRsaKeyPair();
        long now = System.currentTimeMillis();
        X500Name dn = new X500Name("CN=127.0.0.1");
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(keyPair.getPrivate());
        X509Certificate cert = new JcaX509CertificateConverter().getCertificate(
                new JcaX509v3CertificateBuilder(dn, BigInteger.valueOf(now),
                        new Date(now - 60_000), new Date(now + 3_600_000), dn, keyPair.getPublic()).build(signer));
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("server", keyPair.getPrivate(), new char[0], new Certificate[] { cert });
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, new char[0]);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);

        HttpsServer publicIngressServer = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        publicIngressServer.setHttpsConfigurator(new HttpsConfigurator(sslContext));
        publicIngressServer.createContext(archivePath, exchange -> {
            if (!archivePath.equals(exchange.getRequestURI().getRawPath())) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            receivedAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(200, tarBytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(tarBytes);
            }
        });
        publicIngressServer.start();

        SSLSocketFactory originalFactory = HttpsURLConnection.getDefaultSSLSocketFactory();
        HostnameVerifier originalVerifier = HttpsURLConnection.getDefaultHostnameVerifier();
        HttpsURLConnection.setDefaultSSLSocketFactory(sslContext.getSocketFactory());
        HttpsURLConnection.setDefaultHostnameVerifier((hostname, session) -> "127.0.0.1".equals(hostname));

        AtomicReference<String> capturedArgs = new AtomicReference<>();
        WorkspaceSecurity recordingSecurity = new NoopWorkspaceSecurity() {
            @Override
            public String generateAccessToken(int minutes, String organizationId, String workspaceId, String jobId, String stepId) {
                capturedArgs.set(minutes + ":" + organizationId + ":" + workspaceId + ":" + jobId + ":" + stepId);
                return "scoped-public-token";
            }
        };
        try {
            String host = "127.0.0.1:" + publicIngressServer.getAddress().getPort();
            String base = "https://" + host + apiPrefix;
            String publicUrl = "https://" + host + archivePath;
            String dispatch = singleDomain
                    ? """
                      {"remoteContentApiBaseUrl":"%s"}
                      """.formatted(base)
                    : """
                      {"remoteContentHostname":"%s"}
                      """.formatted(host);
            TerraformJob job = new com.fasterxml.jackson.databind.ObjectMapper().readValue(dispatch, TerraformJob.class);
            job.setOrganizationId("org-split");
            job.setWorkspaceId("ws-split");
            job.setJobId("9050");
            job.setStepId("step-split");
            job.setBranch("remote-content");
            job.setEnvironmentVariables(new HashMap<>());

            // apiUrl points to an internal cluster service URL that differs in scheme, host, and port
            SetupWorkspaceImpl setup = new SetupWorkspaceImpl(recordingSecurity, false, new NoopTerraformExecutor(),
                    "http://terrakube-api-service:8080", terrakubeClient(publicUrl), new TarGzArchiver(),
                pinOnFirstUse(), new ObjectMapper());

            File workspaceDir = setup.prepareWorkspace(job);

            Assertions.assertTrue(FileUtils.getFile(workspaceDir, "main.tf").exists());
            Assertions.assertEquals("1:org-split:ws-split:9050:step-split", capturedArgs.get());
            Assertions.assertEquals("Bearer scoped-public-token", receivedAuthHeader.get());
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(originalFactory);
            HttpsURLConnection.setDefaultHostnameVerifier(originalVerifier);
            publicIngressServer.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    public void refusesUntrustedHostBeforeMintingDownloadToken(boolean singleDomain) throws Exception {
        AtomicInteger attackerRequests = new AtomicInteger(0);
        HttpServer attackerServer = startServer(200, new byte[] {1, 2, 3}, null, attackerRequests, null);
        AtomicInteger scopedTokenCalls = new AtomicInteger(0);
        WorkspaceSecurity recordingSecurity = new NoopWorkspaceSecurity() {
            @Override
            public String generateAccessToken(int minutes, String organizationId, String workspaceId, String jobId, String stepId) {
                scopedTokenCalls.incrementAndGet();
                return "scoped-token";
            }
        };
        try {
            String maliciousUrl = "http://127.0.0.1:" + attackerServer.getAddress().getPort()
                    + (singleDomain ? "/api" : "") + "/remote/tfe/v2/configuration-versions/" + UUID.randomUUID() + "/terraformContent.tar.gz";
            TerraformJob job = new TerraformJob();
            job.setOrganizationId("org-split");
            job.setWorkspaceId("ws-split");
            job.setJobId("9051");
            job.setStepId("step-split");
            job.setBranch("remote-content");
            if (singleDomain) {
                job.setRemoteContentApiBaseUrl("http://127.0.0.1:8080/api");
            } else {
                job.setRemoteContentHostname("terrakube-api.example.com");
            }
            job.setEnvironmentVariables(new HashMap<>());

            SetupWorkspaceImpl setup = new SetupWorkspaceImpl(recordingSecurity, false, new NoopTerraformExecutor(),
                    "http://terrakube-api-service:8080", terrakubeClient(maliciousUrl), new TarGzArchiver(),
                pinOnFirstUse(), new ObjectMapper());

            WorkspaceException e = Assertions.assertThrows(WorkspaceException.class, () -> setup.prepareWorkspace(job));

            Assertions.assertInstanceOf(IOException.class, e.getCause());
            Assertions.assertEquals(0, attackerRequests.get());
            Assertions.assertEquals(0, scopedTokenCalls.get());
        } finally {
            attackerServer.stop(0);
        }
    }

    @Test
    void singleDomainRequiresTheConfiguredOriginAndExactPrefix() throws IOException {
        String path = "/remote/tfe/v2/configuration-versions/" + UUID.randomUUID() + "/terraformContent.tar.gz";
        String base = "https://shared.example.com/api";
        String internal = "http://service:8080/client";
        SetupWorkspaceImpl.validateConfigurationVersionSource(
                "https://SHARED.example.com:443/api" + path, internal, null, base);
        SetupWorkspaceImpl.validateConfigurationVersionSource(
                "http://localhost:8080/api" + path, internal, null, "http://localhost:8080/api");
        for (String invalid : List.of(
                "http://shared.example.com/api" + path,
                "https://shared.example.com:8443/api" + path,
                "https://other.example.com/api" + path,
                "https://user@shared.example.com/api" + path,
                "https://shared.example.com" + path,
                "http://service:8080/api" + path,
                base + "/api" + path,
                base + "/../api" + path,
                base + "/%2e%2e/api" + path,
                base + path + "?query",
                base + path + "#fragment")) {
            Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                    invalid, internal, null, base), invalid);
        }
        Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                base + path, internal, "shared.example.com"));
    }

    @Test
    void allowsLegacyDownloadOnClientOriginWithSingleDomainConfigured() throws IOException {
        SetupWorkspaceImpl.validateConfigurationVersionSource(
                "http://service:8080/remote/tfe/v2/configuration-versions/abc/terraformContent.tar.gz",
                "http://service:8080/client", null, "https://shared.example.com/api");
    }

    @Test
    public void requiresHttpsForExpectedHostnameAndRejectsHttpDowngrade() throws Exception {
        String id = UUID.randomUUID().toString();
        String internalApiUrl = "http://terrakube-api-service:8080";
        String publicHost = "terrakube-api.example.com";

        SetupWorkspaceImpl.validateConfigurationVersionSource(
                "https://terrakube-api.example.com/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz",
                internalApiUrl, publicHost);
        SetupWorkspaceImpl.validateConfigurationVersionSource(
                "http://terrakube-api-service:8080/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz",
                internalApiUrl, publicHost);

        Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                "http://terrakube-api.example.com/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz",
                internalApiUrl, publicHost));
        Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                "https://terrakube-api.example.com:8443/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz",
                internalApiUrl, publicHost));
        Assertions.assertThrows(IOException.class, () -> SetupWorkspaceImpl.validateConfigurationVersionSource(
                "https://terrakube-api.example.com/remote/tfe/v2/configuration-versions/" + id + "/terraformContent.tar.gz?foo=bar",
                internalApiUrl, publicHost));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"/", ","})
    public void preparesSeparateAwsProviderConfigsInTheWorkspace(String folder) throws Exception {
        byte[] tarBytes = Files.readAllBytes(Path.of(terraformTarGz()));
        HttpServer server = startServer(200, tarBytes, null, null, null);
        try {
            TerraformJob job = httpTarGzJob(server);
            job.setFolder(folder);
            job.setAwsProviderIdentities(Map.of(
                    "", new AwsWebIdentity("arn:aws:iam::111111111111:role/default", "default-token"),
                    "hub", new AwsWebIdentity("arn:aws:iam::222222222222:role/hub", "hub-token")));
            Path root = httpSetupWorkspaceImpl(server, job, new NoopWorkspaceSecurity()).prepareWorkspace(job).toPath();
            var env = job.getEnvironmentVariables();
            var input = new com.fasterxml.jackson.databind.ObjectMapper().readTree(env.get("TF_VAR_tfc_aws_dynamic_credentials"));
            Path hubConfig = root.resolve(input.at("/aliases/hub/shared_config_file").textValue());
            Path defaultConfig = root.resolve(input.at("/default/shared_config_file").textValue());
            Assertions.assertNotEquals(defaultConfig, hubConfig);
            Assertions.assertTrue(Files.readString(defaultConfig).contains("arn:aws:iam::111111111111:role/default"));
            String[] hub = Files.readString(hubConfig).split("\\n");
            Assertions.assertEquals("[default]", hub[0]);
            Assertions.assertEquals("role_arn = arn:aws:iam::222222222222:role/hub", hub[1]);
            Assertions.assertEquals("hub-token", Files.readString(Path.of(hub[2].substring("web_identity_token_file = ".length()))));
            Assertions.assertFalse(env.containsKey("AWS_ROLE_ARN"));
            var source = new HashMap<>(env);
            source.put("AWS_ACCESS_KEY_ID", "ambient-key");
            source.put("AWS_PROFILE", "other");
            var process = AwsProviderConfigFiles.terraformEnvironment(job, source);
            Assertions.assertEquals(defaultConfig, Path.of(process.get("AWS_CONFIG_FILE")));
            Assertions.assertEquals("", Files.readString(Path.of(process.get("AWS_SHARED_CREDENTIALS_FILE"))));
            for (String key : java.util.List.of("AWS_ACCESS_KEY_ID", "AWS_PROFILE", "AWS_ROLE_ARN",
                    "AWS_WEB_IDENTITY_TOKEN_FILE", "AWS_CONTAINER_CREDENTIALS_FULL_URI")) {
                Assertions.assertTrue(process.containsKey(key));
                Assertions.assertNull(process.get(key));
            }
            Assertions.assertEquals("ambient-key", source.get("AWS_ACCESS_KEY_ID"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void defaultOnlyUsesGeneratedConfigAndFreshWorkspaceUsesApplyToken(@org.junit.jupiter.api.io.TempDir Path temp) throws Exception {
        String savedReference = null;
        for (String phase : java.util.List.of("plan", "apply")) {
            Path root = Files.createDirectory(temp.resolve(phase));
            TerraformJob job = new TerraformJob();
            job.setEnvironmentVariables(new HashMap<>());
            job.setAwsProviderIdentities(Map.of("", new AwsWebIdentity("arn:aws:iam::111111111111:role/" + phase, phase)));
            AwsProviderConfigFiles.prepare(root, job, new ObjectMapper());
            String reference = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(job.getEnvironmentVariables().get("TF_VAR_tfc_aws_dynamic_credentials"))
                    .at("/default/shared_config_file").textValue();
            if (savedReference == null) {
                savedReference = reference;
            }
            Assertions.assertEquals(savedReference, reference);
            Path config = root.resolve(savedReference);
            Assertions.assertEquals(config.toString(), AwsProviderConfigFiles.terraformEnvironment(job, Map.of()).get("AWS_CONFIG_FILE"));
            String pathLine = Files.readAllLines(config).get(2);
            Assertions.assertEquals(phase, Files.readString(Path.of(pathLine.substring("web_identity_token_file = ".length()))));
            FileUtils.deleteDirectory(root.toFile());
        }
    }

    @Test
    public void rejectsInvalidAliasTagsBeforeWritingFiles(@org.junit.jupiter.api.io.TempDir Path root) {
        TerraformJob job = new TerraformJob();
        job.setEnvironmentVariables(new HashMap<>());
        var identity = new AwsWebIdentity("arn:aws:iam::111111111111:role/hub", "token");
        for (String tag : java.util.List.of("TYPE", "a".repeat(129))) {
            job.setAwsProviderIdentities(Map.of(tag, identity));
            var error = Assertions.assertThrows(IOException.class, () -> AwsProviderConfigFiles.prepare(root, job, new ObjectMapper()));
            Assertions.assertEquals("Invalid AWS provider credentials", error.getMessage());
            Assertions.assertFalse(Files.exists(root.resolve(AwsProviderConfigFiles.DIRECTORY)));
        }
    }

    @Test
    public void failedAliasPreparationRemovesOnlyNewCredentials(@org.junit.jupiter.api.io.TempDir Path root) throws Exception {
        TerraformJob job = new TerraformJob();
        job.setEnvironmentVariables(new HashMap<>());
        var identities = new java.util.LinkedHashMap<String, AwsWebIdentity>();
        identities.put("ok", new AwsWebIdentity("arn:aws:iam::111111111111:role/ok", "first-token"));
        identities.put("invalid", new AwsWebIdentity("invalid", "second-token"));
        job.setAwsProviderIdentities(identities);
        Assertions.assertThrows(IOException.class, () -> AwsProviderConfigFiles.prepare(root, job, new ObjectMapper()));
        Path dir = root.resolve(AwsProviderConfigFiles.DIRECTORY);
        Assertions.assertFalse(Files.exists(dir));
        Files.createDirectory(dir);
        Assertions.assertThrows(IOException.class, () -> AwsProviderConfigFiles.prepare(root, job, new ObjectMapper()));
        Assertions.assertTrue(Files.isDirectory(dir));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"true", " TRUE ", "1", "", "yes", "0"})
    public void injectsAwsCredentialsWhenAsked(String value) throws Exception {
        byte[] tarBytes = Files.readAllBytes(Path.of(terraformTarGz()));
        HttpServer server = startServer(200, tarBytes, null, null, null);
        try {
            TerraformJob job = httpTarGzJob(server);
            SetupWorkspace setup = httpSetupWorkspaceImpl(server, job, new NoopWorkspaceSecurity());
            job.getEnvironmentVariables().put("ENABLE_DYNAMIC_CREDENTIALS_AWS", value);
            job.getEnvironmentVariables().put("TERRAKUBE_AWS_CREDENTIALS_FILE", "ze-secret");
            File workspaceDir = setup.prepareWorkspace(job);
            File credsFile = FileUtils.getFile(workspaceDir, "terrakube_config_dynamic_credentials_aws.txt");
            Assertions.assertTrue(credsFile.exists());
            Assertions.assertEquals("ze-secret", FileUtils.readFileToString(credsFile, Charset.defaultCharset()));
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"true", " TRUE ", "1", "", "yes", "0"})
    public void injectsGcpCredentialsWhenAsked(String value) throws Exception {
        byte[] tarBytes = Files.readAllBytes(Path.of(terraformTarGz()));
        HttpServer server = startServer(200, tarBytes, null, null, null);
        try {
            TerraformJob job = httpTarGzJob(server);
            SetupWorkspace setup = httpSetupWorkspaceImpl(server, job, new NoopWorkspaceSecurity());
            job.getEnvironmentVariables().put("ENABLE_DYNAMIC_CREDENTIALS_GCP", value);
            job.getEnvironmentVariables().put("TERRAKUBE_GCP_CREDENTIALS_FILE", "{\"access_token\":\"ze-jwt\"}");
            job.getEnvironmentVariables().put("TERRAKUBE_GCP_CREDENTIALS_CONFIG_FILE",
                    "{\"credential_source\":{\"file\":\"${WORKSPACE_DIRECTORY}/terrakube_dynamic_credentials.json\"}}");

            File workspaceDir = setup.prepareWorkspace(job);
            File jwtFile = FileUtils.getFile(workspaceDir, "terrakube_dynamic_credentials.json");
            File configFile = FileUtils.getFile(workspaceDir, "terrakube_config_dynamic_credentials.json");

            Assertions.assertTrue(jwtFile.exists());
            Assertions.assertTrue(configFile.exists());
            Assertions.assertEquals("{\"access_token\":\"ze-jwt\"}", FileUtils.readFileToString(jwtFile, Charset.defaultCharset()));
            // ${WORKSPACE_DIRECTORY} placeholder must be substituted with the actual clone path.
            Assertions.assertEquals("{\"credential_source\":{\"file\":\"" + workspaceDir.getAbsolutePath()
                    + "/terrakube_dynamic_credentials.json\"}}", FileUtils.readFileToString(configFile, Charset.defaultCharset()));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void disabledDynamicCredentialsDoNotWriteCredentialFiles() throws Exception {
        byte[] tarBytes = Files.readAllBytes(Path.of(terraformTarGz()));
        HttpServer server = startServer(200, tarBytes, null, null, null);
        try {
            TerraformJob job = httpTarGzJob(server);
            SetupWorkspace setup = httpSetupWorkspaceImpl(server, job, new NoopWorkspaceSecurity());
            job.getEnvironmentVariables().put("ENABLE_DYNAMIC_CREDENTIALS_AWS", "false");
            job.getEnvironmentVariables().put("ENABLE_DYNAMIC_CREDENTIALS_GCP", " FALSE ");
            File workspaceDir = setup.prepareWorkspace(job);
            Assertions.assertFalse(new File(workspaceDir, "terrakube_config_dynamic_credentials_aws.txt").exists());
            Assertions.assertFalse(new File(workspaceDir, "terrakube_dynamic_credentials.json").exists());
            Assertions.assertFalse(new File(workspaceDir, "terrakube_config_dynamic_credentials.json").exists());
        } finally {
            server.stop(0);
        }
    }

}
