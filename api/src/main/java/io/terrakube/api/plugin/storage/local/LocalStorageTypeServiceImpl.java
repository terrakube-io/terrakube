package io.terrakube.api.plugin.storage.local;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.io.IOUtils;
import org.apache.commons.io.input.BoundedInputStream;
import io.terrakube.api.plugin.storage.StateHistoryAlreadyExistsException;
import io.terrakube.api.plugin.storage.StepOutputPartsReader;
import io.terrakube.api.plugin.storage.StorageRetryMetrics;
import io.terrakube.api.plugin.storage.StorageTypeService;
import io.terrakube.api.plugin.storage.StorageUnavailableException;
import io.terrakube.api.plugin.storage.UploadSpool;
import io.terrakube.api.plugin.storage.model.ByteRange;
import io.terrakube.api.plugin.storage.model.PresignedUrl;
import io.terrakube.api.plugin.storage.model.StepOutputPart;
import io.terrakube.api.plugin.storage.model.StepOutputStream;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

@Slf4j
@AllArgsConstructor
@Builder
public class LocalStorageTypeServiceImpl implements StorageTypeService {

    private static final String OUTPUT_PARTS_DIRECTORY = "/.terraform-spring-boot/local/output/%s/%s/%s.parts";
    private static final String OUTPUT_DIRECTORY = "/.terraform-spring-boot/local/output/%s/%s/%s.tfoutput";
    private static final String CONTENT_DIRECTORY = "/.terraform-spring-boot/local/content/%s/terraformContent.tar.gz";
    private static final String CONTEXT_DIRECTORY = "/.terraform-spring-boot/local/output/context/%s/context.json";
    private static final String STATE_DIRECTORY = "/.terraform-spring-boot/local/state/%s/%s/%s/%s/terraformLibrary.tfPlan";
    private static final String STATE_DIRECTORY_JSON = "/.terraform-spring-boot/local/state/%s/%s/state/%s.json";
    private static final String NO_DATA_FOUND = "";
    private static final String NO_CONTEXT_FOUND = "{}";
    private static final String LOCAL_BACKEND_DIRECTORY = "/.terraform-spring-boot/local/backend/%s/%s/terraform.tfstate";
    private static final String LOCAL_HISTORY_BACKEND_DIRECTORY = "/.terraform-spring-boot/local/state/%s/%s/state/%s.raw.json";
    private static final String CONTEXT_SPOOL_DIRECTORY = "/.terraform-spring-boot/local/context-spool/%s/%s/%s-%s.json.gz";
    private static final String WRITE_OPERATION = "write";
    private static final String WRITE_COMPLETED = "Write file {} completed";

    @NonNull
    private StorageRetryMetrics storageRetryMetrics;

    // File.exists() returning false is the not-found signal, unchanged from before. An
    // IOException reading a file that does exist is a genuine failure (disk, permissions) -
    // retried, then thrown as StorageUnavailableException instead of silently collapsing into
    // the same empty result as a real "not found" (#3671).
    private byte[] readFile(String path) {
        File file = new File(FileUtils.getUserDirectoryPath().concat(path));
        if (!file.exists()) {
            return new byte[0];
        }
        return storageRetryMetrics.withRetry("local", "read", () -> java.nio.file.Files.readAllBytes(file.toPath()));
    }

    // Shared by every write path (state, context, policy evaluation, and the CLI-driven
    // configuration tarball) - a failed write now fails the caller instead of logging and
    // returning as if it succeeded (#3671).
    private void writeFile(String path, byte[] data) {
        storageRetryMetrics.withRetry("local", WRITE_OPERATION, () -> {
            File file = new File(FileUtils.getUserDirectoryPath().concat(FilenameUtils.separatorsToSystem(path)));
            FileUtils.forceMkdir(file.getParentFile());
            FileUtils.writeByteArrayToFile(file, data);
            log.info(WRITE_COMPLETED, path);
            return null;
        });
    }

    @Override
    public byte[] getStepOutput(String organizationId, String jobId, String stepId) {
        log.info("Searching: /.terraform-spring-boot/local/tfoutput/{}/{}/{}.tfoutput", organizationId, jobId, stepId);
        return readFile(String.format(OUTPUT_DIRECTORY, organizationId, jobId, stepId));
    }

    @Override
    public StepOutputStream getStepOutputStream(String organizationId, String jobId, String stepId, ByteRange range) {
        String path = String.format(OUTPUT_DIRECTORY, organizationId, jobId, stepId);
        File file = new File(FileUtils.getUserDirectoryPath().concat(path));
        if (!file.exists()) {
            return StepOutputStream.missing();
        }
        long total = file.length();
        try {
            if (range == null) {
                return StepOutputStream.of(new FileInputStream(file), total, total);
            }
            long start = range.isSuffix() ? Math.max(0, total - range.getSuffixLength()) : range.getStart();
            long endInclusive = range.isSuffix() ? total - 1
                    : (range.getEnd() >= 0 ? Math.min(range.getEnd(), total - 1) : total - 1);
            if (start >= total) {
                return StepOutputStream.missing();
            }
            long partLength = endInclusive - start + 1;
            FileInputStream fis = new FileInputStream(file);
            IOUtils.skipFully(fis, start);
            InputStream bounded = BoundedInputStream.builder().setInputStream(fis).setMaxCount(partLength).get();
            String contentRange = "bytes " + start + "-" + endInclusive + "/" + total;
            return StepOutputStream.partial(bounded, partLength, contentRange, total);
        } catch (IOException e) {
            log.error("Failed to open local step output {}: {}", path, e.getMessage());
            return StepOutputStream.missing();
        }
    }

    private File outputPartsFolder(String organizationId, String jobId, String stepId) {
        return new File(FileUtils.getUserDirectoryPath().concat(String.format(OUTPUT_PARTS_DIRECTORY, organizationId, jobId, stepId)));
    }

    @Override
    public List<StepOutputPart> listStepOutputParts(String organizationId, String jobId, String stepId) {
        File[] files = outputPartsFolder(organizationId, jobId, stepId).listFiles(File::isFile);
        if (files == null) {
            return List.of();
        }
        return java.util.Arrays.stream(files).map(f -> new StepOutputPart(f.getName(), f.length())).toList();
    }

    @Override
    public InputStream openStepOutputPart(String organizationId, String jobId, String stepId, String partName, long offset, long length) throws IOException {
        StepOutputPartsReader.requirePartName(partName);
        FileInputStream in = new FileInputStream(new File(outputPartsFolder(organizationId, jobId, stepId), partName));
        try {
            IOUtils.skipFully(in, offset);
        } catch (IOException e) {
            in.close();
            throw e;
        }
        return BoundedInputStream.builder().setInputStream(in).setMaxCount(length).get();
    }


    @Override
    public Optional<InputStream> openPlan(String org, String ws, String job, String step, boolean json) throws java.io.IOException {
        String key = String.format("state/%s/%s/%s/%s/terraformLibrary.tfPlan", org, ws, job, step) + (json ? ".json" : "");
        Path path = resolveSafeLocalTarget(key);
        return Files.exists(path) ? Optional.of(Files.newInputStream(path)) : Optional.empty();
    }

    @Override
    public byte[] getTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId) {
        log.info("Searching: /.terraform-spring-boot/local/state/{}/{}/{}/{}/terraformLibrary.tfPlan", organizationId, workspaceId, jobId, stepId);
        return readFile(String.format(STATE_DIRECTORY, organizationId, workspaceId, jobId, stepId));
    }

    @Override
    public byte[] getTerraformStateJson(String organizationId, String workspaceId, String stateFileName) {
        log.info("Searching: /.terraform-spring-boot/local/state/{}/{}/state/{}.json", organizationId, workspaceId, stateFileName);
        return readFile(String.format(STATE_DIRECTORY_JSON, organizationId, workspaceId, stateFileName));
    }

    @Override
    public void uploadTerraformStateJson(String organizationId, String workspaceId, String stateJson, String stateJsonHistoryId) {
        String newStateFileJson = String.format(STATE_DIRECTORY_JSON, organizationId, workspaceId, stateJsonHistoryId);
        log.info("newFileJson: {}", newStateFileJson);
        writeFile(newStateFileJson, stateJson.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public byte[] getCurrentTerraformState(String organizationId, String workspaceId) {
        String currentStateFile = String.format(LOCAL_BACKEND_DIRECTORY, organizationId, workspaceId);
        log.info("newFilename: {}", currentStateFile);
        return readFile(currentStateFile);
    }

    @Override
    public byte[] readCurrentStatePrefix(String organizationId, String workspaceId, int length) {
        if (length <= 0) throw new IllegalArgumentException("State prefix length must be positive");
        String key = String.format(LOCAL_BACKEND_DIRECTORY, organizationId, workspaceId);
        Path path = Path.of(FileUtils.getUserDirectoryPath().concat(key));
        return storageRetryMetrics.withRetry("local", "read", () -> {
            try (var stream = Files.newInputStream(path)) {
                return stream.readNBytes(length);
            } catch (java.nio.file.NoSuchFileException _) {
                return new byte[0];
            }
        });
    }

    @Override
    public void saveCurrentTerraformState(String organizationId, String workspaceId, byte[] stateData) {
        String currentStateFile = String.format(LOCAL_BACKEND_DIRECTORY, organizationId, workspaceId);
        log.info("Saving current local state file: {}", currentStateFile);
        writeFile(currentStateFile, stateData);
    }

    @Override
    public void deleteCurrentTerraformState(String organizationId, String workspaceId) {
        String currentStateFile = String.format(LOCAL_BACKEND_DIRECTORY, organizationId, workspaceId);
        log.info("Deleting current local state file: {}", currentStateFile);
        storageRetryMetrics.withRetry("local", "delete", () -> {
            File file = new File(FileUtils.getUserDirectoryPath().concat(FilenameUtils.separatorsToSystem(currentStateFile)));
            if (file.exists()) {
                FileUtils.deleteQuietly(file);
            }
            return null;
        });
    }

    @Override
    public void uploadState(String organizationId, String workspaceId, String terraformState, String historyId) {
        String newStateFile = String.format(LOCAL_BACKEND_DIRECTORY, organizationId, workspaceId);
        String newRawStateFile = String.format(LOCAL_HISTORY_BACKEND_DIRECTORY, organizationId, workspaceId, historyId);
        log.info("newFilename: {}", newStateFile);
        log.info("newRawFilename: {}", newRawStateFile);
        byte[] data = terraformState.getBytes(StandardCharsets.UTF_8);
        writeFile(newStateFile, data);
        writeFile(newRawStateFile, data);
    }

    @Override
    public void saveTerraformStateJsonHistory(
            String organizationId, String workspaceId, String historyId, Path file, long contentLength) {
        String newStateFileJson = String.format("state/%s/%s/state/%s.json", organizationId, workspaceId, historyId);
        log.info("newFileJson (write-once): {}", newStateFileJson);
        saveFileWriteOnce(resolveSafeLocalTarget(newStateFileJson), file);
    }

    @Override
    public void saveRawStateHistory(
            String organizationId, String workspaceId, String historyId, Path file, long contentLength) {
        String newRawStateFile = String.format("state/%s/%s/state/%s.raw.json", organizationId, workspaceId, historyId);
        log.info("newRawFilename (write-once): {}", newRawStateFile);
        saveFileWriteOnce(resolveSafeLocalTarget(newRawStateFile), file);
    }

    private void saveFileWriteOnce(Path target, Path source) {
        if (Files.exists(target)) {
            throw new StateHistoryAlreadyExistsException("State history snapshot already exists: " + target.getFileName());
        }
        try {
            Files.createDirectories(target.getParent());
            Path temporary = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".part");
            try {
                Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
                boolean created = Boolean.TRUE.equals(storageRetryMetrics.withRetry("local", WRITE_OPERATION, () -> {
                    try {
                        moveIntoPlaceWriteOnce(temporary, target);
                        return true;
                    } catch (FileAlreadyExistsException e) {
                        return false;
                    }
                }));
                if (!created) {
                    throw new StateHistoryAlreadyExistsException(
                            "State history snapshot already exists: " + target.getFileName());
                }
                log.info(WRITE_COMPLETED, target);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new StorageUnavailableException("Unable to write state history " + target.getFileName(), e);
        }
    }

    private static Path moveIntoPlaceWriteOnce(Path temporary, Path target) throws IOException {
        // Link a fully written sibling atomically. Existing targets can never be replaced.
        return Files.createLink(target, temporary);
    }

    @Override
    public String saveContext(int jobId, String jobContext) {
        String contextFilename = String.format(CONTEXT_DIRECTORY, jobId);
        log.info("contextFile: {}", contextFilename);
        writeFile(contextFilename, jobContext.getBytes(StandardCharsets.UTF_8));
        return jobContext;
    }

    @Override
    public String getContext(int jobId) {
        String searchContextFile = String.format(CONTEXT_DIRECTORY, jobId);
        log.info("contextFile: {}", searchContextFile);
        byte[] bytes = readFile(searchContextFile);
        if (bytes != null && bytes.length > 0) {
            return new String(bytes, StandardCharsets.UTF_8);
        } else {
            return NO_CONTEXT_FOUND;
        }
    }

    @Override
    public void createContentFile(String contentId, InputStream inputStream){
        String contentFile = String.format(CONTENT_DIRECTORY, contentId);
        log.info("contentFile: {}", contentFile);

        // Streamed to a temp file next to the target, then renamed over it: never held in memory,
        // and a failed read leaves no partial content behind (#3852).
        Path target = Path.of(FileUtils.getUserDirectoryPath().concat(FilenameUtils.separatorsToSystem(contentFile)));
        try {
            Files.createDirectories(target.getParent());
        } catch (IOException e) {
            throw new StorageUnavailableException("Unable to create the content directory for " + contentId, e);
        }
        Path spooled = UploadSpool.spool(contentId, inputStream, target.getParent());
        try {
            storageRetryMetrics.withRetry("local", WRITE_OPERATION, () -> Files.move(spooled, target, StandardCopyOption.REPLACE_EXISTING));
            log.info(WRITE_COMPLETED, contentFile);
        } finally {
            UploadSpool.delete(spooled);
        }
    }

    @Override
    public byte[] getContentFile(String contentId) {
        String contentFile = String.format(CONTENT_DIRECTORY, contentId);
        log.info("contentFile: {}", contentFile);
        byte[] bytes = readFile(contentFile);
        if (bytes != null && bytes.length > 0) {
            return bytes;
        } else {
            return NO_DATA_FOUND.getBytes(StandardCharsets.UTF_8);
        }
    }

    @Override
    public void deleteModuleStorage(String organizationName, String moduleName, String providerName) {
        try {
            String registryPath = String.format("%s/.terraform-spring-boot/local/modules/%s/%s/%s", FileUtils.getUserDirectoryPath(), organizationName, moduleName, providerName);
            log.warn("Delete module folder: {}", registryPath);
            FileUtils.cleanDirectory(new File(registryPath));
        } catch (IOException e) {
            log.error(e.getMessage());
        }
    }

    @Override
    public void deleteModuleVersionStorage(String organizationName, String moduleName, String providerName, String version,
            String deletedVersionId) {
        String archives = StorageTypeService.deletedVersionArchives(version, deletedVersionId);
        String modulePath = String.format("modules/%s/%s/%s/", organizationName, moduleName, providerName);
        Path archive = registryPath(modulePath + version + "/module.zip");
        storageRetryMetrics.withRetry("local", "delete", () -> {
            if (archives != null) {
                FileUtils.deleteDirectory(registryPath(modulePath + archives).toFile());
            }
            return Files.deleteIfExists(archive);
        });
    }

    /** Where the registry service's local storage reads {@code readObject(key)}: {@code ~/.terraform-spring-boot/local/}. */
    static Path registryBase() {
        return Path.of(FileUtils.getUserDirectoryPath(), ".terraform-spring-boot", "local").toAbsolutePath().normalize();
    }

    private static Path registryPath(String key) {
        Path base = registryBase();
        Path resolved = base.resolve(key).normalize();
        if (!resolved.startsWith(base) || resolved.equals(base)) {
            throw new IllegalArgumentException("Registry key escapes the storage directory: " + key);
        }
        return resolved;
    }

    @Override
    public void writeRegistryObject(String key, Path file, String contentType) {
        Path target = registryPath(StorageTypeService.requireRegistryKey(key, false));
        try {
            Files.createDirectories(target.getParent());
            // Copied next to the target, then renamed over it: a reader never sees a partial file.
            Path temporary = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".part");
            try {
                Files.copy(file, temporary, StandardCopyOption.REPLACE_EXISTING);
                storageRetryMetrics.withRetry("local", WRITE_OPERATION, () -> moveIntoPlace(temporary, target));
            } finally {
                Files.deleteIfExists(temporary);
            }
            log.info(WRITE_COMPLETED, target);
        } catch (IOException e) {
            throw new StorageUnavailableException("Unable to write " + key, e);
        }
    }

    /** Renames atomically where the file system can; elsewhere (some network or overlay mounts) replaces in place. */
    static Path moveIntoPlace(Path temporary, Path target) throws IOException {
        try {
            return Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException _) {
            return Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Override
    public boolean registryObjectExists(String key) {
        return Files.isRegularFile(registryPath(StorageTypeService.requireRegistryKey(key, false)));
    }

    @Override
    public void deleteRegistryObjects(String keyPrefix) {
        Path directory = registryPath(StorageTypeService.requireRegistryPrefix(keyPrefix));
        try {
            if (Files.exists(directory)) {
                FileUtils.deleteDirectory(directory.toFile());
                log.warn("Deleted folder {}", directory);
            }
        } catch (IOException e) {
            throw new StorageUnavailableException("Unable to delete " + keyPrefix, e);
        }
    }

    @Override
    public void deleteWorkspaceOutputData(String organizationId, List<Integer> jobList) {
        try {
            for (Integer jobId : jobList) {
                String workspaceOutputFolder = String.format("%s/.terraform-spring-boot/local/output/%s/%s", FileUtils.getUserDirectoryPath(), organizationId, jobId);
                File outputDir = new File(workspaceOutputFolder);
                if (outputDir.exists()) {
                    log.warn("Delete workspace output folder: {}", workspaceOutputFolder);
                    FileUtils.cleanDirectory(outputDir);
                }

                String contextSpoolFolder = String.format("%s/.terraform-spring-boot/local/context-spool/%s/%s", getLocalBasePath(), organizationId, jobId);
                File spoolDir = new File(contextSpoolFolder);
                if (spoolDir.exists()) {
                    log.warn("Delete workspace context spool folder: {}", contextSpoolFolder);
                    FileUtils.deleteQuietly(spoolDir);
                }
            }
        } catch (IOException e) {
            log.error(e.getMessage());
        }
    }

    @Override
    public void deleteWorkspaceStateData(String organizationId, String workspaceId) {
        FileUtils.deleteQuietly(artifactsDirectory(organizationId, workspaceId, null));
        try {
            String statePath = String.format("%s/.terraform-spring-boot/local/state/%s/%s", FileUtils.getUserDirectoryPath(), organizationId, workspaceId);
            log.warn("Delete workspace state folder: {}", statePath);
            FileUtils.cleanDirectory(new File(statePath));

            statePath = String.format("%s/.terraform-spring-boot/local/backend/%s/%s/", FileUtils.getUserDirectoryPath(), organizationId, workspaceId);
            log.warn("Delete workspace state folder: {}", statePath);
            FileUtils.cleanDirectory(new File(statePath));
        } catch (IOException e) {
            log.error(e.getMessage());
        }
    }

    @Override
    public void deleteJobArtifacts(String organizationId, String workspaceId, int jobId) {
        FileUtils.deleteQuietly(artifactsDirectory(organizationId, workspaceId, jobId));
    }

    private File artifactsDirectory(String organizationId, String workspaceId, Integer jobId) {
        String path = String.format("%s/.terraform-spring-boot/local/plan-artifacts/%s/%s", FileUtils.getUserDirectoryPath(), organizationId, workspaceId);
        return new File(jobId == null ? path : path + "/" + jobId);
    }

    @Override
    public boolean migrateToOrganization(String organizationId, String workspaceId, String migrateToOrganizationId) {

        String sourceOutputDirectory = String.format("%s/.terraform-spring-boot/local/output/%s/%s", FileUtils.getUserDirectoryPath(), organizationId, workspaceId);
        String sourceOutputTarget = String.format("%s/.terraform-spring-boot/local/output/%s", FileUtils.getUserDirectoryPath(), migrateToOrganizationId);
        migrateDirectory(new File(sourceOutputDirectory), new File(sourceOutputTarget));

        String stateDirectory = String.format("%s/.terraform-spring-boot/local/state/%s/%s", FileUtils.getUserDirectoryPath(), organizationId, workspaceId);
        String stateTargetDirectory = String.format("%s/.terraform-spring-boot/local/state/%s", FileUtils.getUserDirectoryPath(), migrateToOrganizationId);
        migrateDirectory(new File(stateDirectory), new File(stateTargetDirectory));

        String terraformStateDirectory = String.format("%s/.terraform-spring-boot/local/backend/%s/%s", FileUtils.getUserDirectoryPath(), organizationId, workspaceId);
        String terraformStateTargetDirectory = String.format("%s/.terraform-spring-boot/local/backend/%s", FileUtils.getUserDirectoryPath(), migrateToOrganizationId);
        migrateDirectory(new File(terraformStateDirectory), new File(terraformStateTargetDirectory));

        return true;
    }

    public void migrateDirectory(File sourceDirectory, File targetDirectory) {
        try {
            FileUtils.moveToDirectory(sourceDirectory, targetDirectory, true);
            log.info("Moving folder {} to {} successfully!", sourceDirectory.getAbsolutePath(), targetDirectory.getAbsolutePath());
        } catch (IOException e) {
            log.info("An error occurred while copying the folder {}: {}",sourceDirectory.getAbsolutePath(), e.getMessage());
        }
    }

    @Override
    public void uploadPolicyEvaluation(String storageUri, String policyEvaluationJson) {
        String relativePath = storageUri.startsWith("/") ? storageUri.substring(1) : storageUri;
        String path = "/.terraform-spring-boot/local/" + relativePath;
        writeFile(path, policyEvaluationJson.getBytes(StandardCharsets.UTF_8));
        log.info("Policy evaluation saved to local storage: {}", path);
    }

    @Override
    public String getPolicyEvaluation(String storageUri) {
        String relativePath = storageUri.startsWith("/") ? storageUri.substring(1) : storageUri;
        String path = "/.terraform-spring-boot/local/" + relativePath;
        byte[] bytes = readFile(path);
        if (bytes != null && bytes.length > 0) {
            return new String(bytes, StandardCharsets.UTF_8);
        } else {
            return "{}";
        }
    }

    @Override
    public void deletePolicyEvaluation(String storageUri) {
        try {
            String relativePath = storageUri.startsWith("/") ? storageUri.substring(1) : storageUri;
            String path = "/.terraform-spring-boot/local/" + relativePath;
            File file = new File(FileUtils.getUserDirectoryPath().concat(FilenameUtils.separatorsToSystem(path)));
            if (file.exists()) {
                boolean deleted = file.delete();
                log.info("Policy evaluation file deleted: {}, success: {}", file.getAbsolutePath(), deleted);
                File parent = file.getParentFile();
                if (parent != null && parent.isDirectory()) {
                    File[] children = parent.listFiles();
                    if (children != null && children.length == 0) {
                        FileUtils.deleteDirectory(parent);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Failed to delete policy evaluation from local storage: {}", e.getMessage());
        }
    }

    private File resolveSafeFile(String basePath, String relativePath) throws SecurityException {
        java.nio.file.Path base = java.nio.file.Paths.get(basePath, ".terraform-spring-boot/local/context-spool").toAbsolutePath().normalize();
        String rel = FilenameUtils.separatorsToSystem(relativePath.startsWith("/") ? relativePath.substring(1) : relativePath);
        java.nio.file.Path target = java.nio.file.Paths.get(basePath, rel).toAbsolutePath().normalize();
        if (!target.startsWith(base)) {
            throw new SecurityException("Potential path traversal attempt detected for path: " + relativePath);
        }
        return target.toFile();
    }

    private String getLocalBasePath() {
        String sharedDir = System.getProperty("terrakube.local.shared.directory", System.getenv("TERRAKUBE_LOCAL_SHARED_DIRECTORY"));
        return (sharedDir != null && !sharedDir.isBlank()) ? sharedDir : FileUtils.getUserDirectoryPath();
    }

    @Override
    public byte[] getSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
        String path = String.format(CONTEXT_SPOOL_DIRECTORY, organizationId, jobId, stepId, phase);
        File file = resolveSafeFile(getLocalBasePath(), path);
        if (!file.exists()) {
            return null;
        }
        byte[] bytes = storageRetryMetrics.withRetry("local", "spool-read", () -> java.nio.file.Files.readAllBytes(file.toPath()));
        return (bytes != null && bytes.length > 0) ? bytes : null;
    }

    @Override
    public void deleteSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
        String path = String.format(CONTEXT_SPOOL_DIRECTORY, organizationId, jobId, stepId, phase);
        log.info("Deleting spooled context patch from local storage: {}", path);
        storageRetryMetrics.withRetry("local", "delete", () -> {
            try {
                File file = resolveSafeFile(getLocalBasePath(), path);
                if (file.exists()) {
                    FileUtils.deleteQuietly(file);
                    log.info("Successfully deleted spooled context patch {}", path);
                }
            } catch (Exception e) {
                log.warn("Error deleting spooled context patch from local storage: {}", e.getMessage());
            }
            return null;
        });
    }

    @Override
    public boolean hasSpooledContextPatch(String organizationId, String jobId, String stepId, String phase) {
        try {
            String path = String.format(CONTEXT_SPOOL_DIRECTORY, organizationId, jobId, stepId, phase);
            File file = resolveSafeFile(getLocalBasePath(), path);
            return file.exists() && file.isFile();
        } catch (Exception e) {
            log.warn("Error probing spooled context patch in local storage: {}", e.getMessage());
            return false;
        }
    }

    private Path resolveSafeLocalTarget(String relativeUnderLocalRoot) {
        Path base = registryBase();
        Path target = base.resolve(relativeUnderLocalRoot).normalize();
        if (!target.startsWith(base) || target.equals(base)) {
            throw new IllegalArgumentException("Storage path escapes local root: " + relativeUnderLocalRoot);
        }
        return target;
    }

    private void saveStreamAtomically(Path target, String spoolId, InputStream content) {
        try {
            Files.createDirectories(target.getParent());
        } catch (IOException e) {
            throw new StorageUnavailableException("Unable to create storage directory for " + spoolId, e);
        }
        Path spooled = UploadSpool.spool(spoolId, content, target.getParent());
        try {
            storageRetryMetrics.withRetry("local", WRITE_OPERATION, () -> moveIntoPlace(spooled, target));
            log.info(WRITE_COMPLETED, target);
        } finally {
            UploadSpool.delete(spooled);
        }
    }

    private static String artifactRelativePath(String organizationId, String workspaceId, int jobId, String stepId) {
        if (stepId != null && !stepId.isBlank()) {
            return String.format("plan-artifacts/%s/%s/%d/%s/plan-artifacts.tar.gz",
                    organizationId, workspaceId, jobId, stepId.trim());
        }
        return String.format("plan-artifacts/%s/%s/%d/plan-artifacts.tar.gz", organizationId, workspaceId, jobId);
    }

    @Override
    public void saveTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId,
                                  InputStream content, long contentLength) {
        String rel = String.format("state/%s/%s/%s/%s/terraformLibrary.tfPlan", organizationId, workspaceId, jobId, stepId);
        saveStreamAtomically(resolveSafeLocalTarget(rel), "plan-" + jobId + "-" + stepId, content);
    }

    @Override
    public void saveTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId,
                                      InputStream content, long contentLength) {
        String rel = String.format("state/%s/%s/%s/%s/terraformLibrary.tfPlan.json", organizationId, workspaceId, jobId, stepId);
        saveStreamAtomically(resolveSafeLocalTarget(rel), "plan-json-" + jobId + "-" + stepId, content);
    }

    @Override
    public byte[] getTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId) {
        String rel = String.format("state/%s/%s/%s/%s/terraformLibrary.tfPlan.json", organizationId, workspaceId, jobId, stepId);
        Path target = resolveSafeLocalTarget(rel);
        if (!Files.exists(target)) {
            return new byte[0];
        }
        return storageRetryMetrics.withRetry("local", "read", () -> Files.readAllBytes(target));
    }

    @Override
    public void saveStepOutput(String organizationId, String jobId, String stepId,
                               InputStream content, long contentLength) {
        String rel = String.format("output/%s/%s/%s.tfoutput", organizationId, jobId, stepId);
        saveStreamAtomically(resolveSafeLocalTarget(rel), "output-" + jobId + "-" + stepId, content);
    }

    @Override
    public void saveStepOutputPart(String organizationId, String jobId, String stepId, int partNumber,
                                   InputStream content, long contentLength) {
        String partName = StorageTypeService.formatOutputPartName(partNumber);
        String rel = String.format("output/%s/%s/%s.parts/%s", organizationId, jobId, stepId, partName);
        saveStreamAtomically(resolveSafeLocalTarget(rel), "output-part-" + jobId + "-" + stepId + "-" + partNumber, content);
    }

    @Override
    public void deleteStepOutputPart(String organizationId, String jobId, String stepId, int partNumber) {
        String partName = StorageTypeService.formatOutputPartName(partNumber);
        String rel = String.format("output/%s/%s/%s.parts/%s", organizationId, jobId, stepId, partName);
        Path target = resolveSafeLocalTarget(rel);
        storageRetryMetrics.withRetry("local", "delete", () -> {
            Files.deleteIfExists(target);
            return null;
        });
    }

    @Override
    public void deleteStepOutputParts(String organizationId, String jobId, String stepId) {
        String rel = String.format("output/%s/%s/%s.parts", organizationId, jobId, stepId);
        Path folder = resolveSafeLocalTarget(rel);
        if (Files.exists(folder)) {
            FileUtils.deleteQuietly(folder.toFile());
        }
    }

    @Override
    public Optional<PresignedUrl> generateArtifactUploadUrl(String organizationId, String workspaceId,
                                                            int jobId, Duration ttl) {
        return Optional.empty();
    }

    @Override
    public Optional<PresignedUrl> generateArtifactDownloadUrl(String organizationId, String workspaceId,
                                                              int jobId, Duration ttl) {
        return Optional.empty();
    }

    @Override
    public void saveJobArtifactsStream(String organizationId, String workspaceId, int jobId,
                                       InputStream content, long contentLength) {
        saveJobArtifactsStream(organizationId, workspaceId, jobId, null, content, contentLength);
    }

    @Override
    public void saveJobArtifactsStream(String organizationId, String workspaceId, int jobId, String stepId,
                                       InputStream content, long contentLength) {
        Path target = resolveSafeLocalTarget(artifactRelativePath(organizationId, workspaceId, jobId, stepId));
        saveStreamAtomically(target, "artifacts-" + jobId, content);
    }

    @Override
    public Optional<InputStream> openJobArtifactsStream(String organizationId, String workspaceId, int jobId) {
        return openJobArtifactsStream(organizationId, workspaceId, jobId, null);
    }

    @Override
    public Optional<InputStream> openJobArtifactsStream(String organizationId, String workspaceId,
                                                          int jobId, String stepId) {
        Path target = resolveSafeLocalTarget(artifactRelativePath(organizationId, workspaceId, jobId, stepId));
        if (!Files.isRegularFile(target) && stepId != null && !stepId.isBlank()) {
            target = resolveSafeLocalTarget(artifactRelativePath(organizationId, workspaceId, jobId, null));
        }
        if (!Files.isRegularFile(target)) {
            return Optional.empty();
        }
        Path finalTarget = target;
        return storageRetryMetrics.withRetry("local", "read", () -> Optional.of(Files.newInputStream(finalTarget)));
    }

    private static String binaryRelativePath(String tool, String version, String os, String arch) {
        return String.format("tfbinary/%s/%s/%s_%s/%s", tool, version, os, arch, tool);
    }

    private static String binaryChecksumRelativePath(String tool, String version, String os, String arch) {
        return binaryRelativePath(tool, version, os, arch) + ".sha256";
    }

    private void copyFileAtomically(Path source, Path target) {
        try {
            Files.createDirectories(target.getParent());
            Path temporary = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".part");
            try {
                Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
                storageRetryMetrics.withRetry("local", WRITE_OPERATION, () -> moveIntoPlace(temporary, target));
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException e) {
            throw new StorageUnavailableException("Unable to store cached binary " + target.getFileName(), e);
        }
    }

    @Override
    public void inventoryBinaries(java.util.function.Consumer<String> accept) {
        Path root = resolveSafeLocalTarget("tfbinary");
        if (Files.notExists(root)) return;
        try (var paths = Files.walk(root, 4)) {
            paths.filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .forEach(p -> accept.accept(root.relativize(p).toString().replace(java.io.File.separatorChar, '/')));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Override
    public Optional<String> binaryIdentity(String key) {
        try {
            var attrs = Files.readAttributes(resolveSafeLocalTarget("tfbinary/" + key),
                    java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile()) return Optional.empty();
            return Optional.of(attrs.fileKey() + ":" + attrs.lastModifiedTime() + ":" + attrs.size());
        } catch (java.nio.file.NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Override
    public boolean cachedBinaryExists(String tool, String version, String os, String arch) {
        Path bin = resolveSafeLocalTarget(binaryRelativePath(tool, version, os, arch));
        Path sum = resolveSafeLocalTarget(binaryChecksumRelativePath(tool, version, os, arch));
        return Files.isRegularFile(bin) && Files.isRegularFile(sum);
    }

    @Override
    public void saveCachedBinary(String tool, String version, String os, String arch, Path file, String sha256) {
        Path bin = resolveSafeLocalTarget(binaryRelativePath(tool, version, os, arch));
        Path sum = resolveSafeLocalTarget(binaryChecksumRelativePath(tool, version, os, arch));
        copyFileAtomically(file, bin);
        try {
            Path tempSum = Files.createTempFile(sum.getParent(), sum.getFileName().toString(), ".part");
            try {
                Files.writeString(tempSum, sha256, StandardCharsets.UTF_8);
                storageRetryMetrics.withRetry("local", WRITE_OPERATION, () -> moveIntoPlace(tempSum, sum));
            } finally {
                Files.deleteIfExists(tempSum);
            }
        } catch (IOException e) {
            throw new StorageUnavailableException("Unable to write cached binary checksum for " + tool, e);
        }
    }

    @Override
    public Optional<String> getCachedBinaryChecksum(String tool, String version, String os, String arch) {
        Path sum = resolveSafeLocalTarget(binaryChecksumRelativePath(tool, version, os, arch));
        if (!Files.isRegularFile(sum)) {
            return Optional.empty();
        }
        String content = storageRetryMetrics.withRetry("local", "read", () -> Files.readString(sum, StandardCharsets.UTF_8)).trim();
        return content.isEmpty() ? Optional.empty() : Optional.of(content);
    }

    @Override
    public Optional<PresignedUrl> generateBinaryDownloadUrl(String tool, String version, String os, String arch, Duration ttl) {
        return Optional.empty();
    }

    @Override
    public Optional<InputStream> openCachedBinaryStream(String tool, String version, String os, String arch) {
        Path bin = resolveSafeLocalTarget(binaryRelativePath(tool, version, os, arch));
        if (!Files.isRegularFile(bin)) {
            return Optional.empty();
        }
        return storageRetryMetrics.withRetry("local", "read", () -> Optional.of(Files.newInputStream(bin)));
    }
}
