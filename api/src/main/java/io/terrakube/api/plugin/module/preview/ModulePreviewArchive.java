package io.terrakube.api.plugin.module.preview;

import io.terrakube.common.storage.ModulePreviewObject;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;

/** Read committed blobs directly. Never check out the branch, run filters, or follow links or submodules. */
final class ModulePreviewArchive {

    private static final int MAX_FILES = 4096;
    private static final int MAX_PATH_BYTES = 1024;
    private static final LocalDateTime ZIP_TIME = LocalDateTime.of(2000, 1, 1, 0, 0);

    private ModulePreviewArchive() {
    }

    static String write(Repository repository, ObjectId head, String folder, Path output) throws IOException {
        ObjectId root = rootTree(repository, head, folder);
        long remaining = ModulePreviewObject.MAX_ARCHIVE_BYTES;
        Set<String> names = new HashSet<>();
        try (TreeWalk files = new TreeWalk(repository);
                ZipArchiveOutputStream archive = new ZipArchiveOutputStream(output)) {
            files.addTree(root);
            files.setRecursive(true);
            while (files.next()) {
                FileMode mode = files.getFileMode(0);
                if (mode != FileMode.REGULAR_FILE && mode != FileMode.EXECUTABLE_FILE) {
                    throw invalid("Previews cannot include symbolic links or Git submodules.");
                }
                String name = files.getPathString();
                if (files.getPathLength() > MAX_PATH_BYTES || !safePath(name)
                        || !Arrays.equals(files.getRawPath(), name.getBytes(StandardCharsets.UTF_8))
                        || !names.add(name.toLowerCase(Locale.ROOT))) {
                    throw invalid("The module contains an unsupported or ambiguous file name.");
                }
                if (containsLocalState(name)) {
                    throw invalid("Remove Terraform state, working directories and CLI credentials before publishing.");
                }
                long size = files.getObjectReader().getObjectSize(files.getObjectId(0), Constants.OBJ_BLOB);
                if (size < 0 || size > remaining || names.size() > MAX_FILES) {
                    throw tooLarge();
                }
                remaining -= size;
                var entry = new ZipArchiveEntry(name);
                // Fixed local time and stored entries keep the digest stable across replicas and JDK updates.
                entry.setTimeLocal(ZIP_TIME);
                entry.setMethod(ZipEntry.STORED);
                entry.setUnixMode(mode.getBits());
                archive.putArchiveEntry(entry);
                repository.open(files.getObjectId(0), Constants.OBJ_BLOB).copyTo(archive);
                archive.closeArchiveEntry();
            }
        }
        if (names.isEmpty()) {
            throw invalid("The module folder is empty.");
        }
        if (Files.size(output) > ModulePreviewObject.MAX_ARCHIVE_BYTES) {
            throw tooLarge();
        }
        return digest(output);
    }

    private static ObjectId rootTree(Repository repository, ObjectId head, String folder) throws IOException {
        try (RevWalk walk = new RevWalk(repository)) {
            var root = walk.parseCommit(head).getTree();
            if (folder == null || folder.isEmpty() || ".".equals(folder) || "/".equals(folder)) {
                return root;
            }
            String relative = folder.startsWith("./") ? folder.substring(2) : folder;
            if (relative.startsWith("/")) {
                relative = relative.substring(1);
            }
            if (relative.endsWith("/")) {
                relative = relative.substring(0, relative.length() - 1);
            }
            if (!safePath(relative)) {
                throw invalid("Select a module folder inside the repository.");
            }
            try (TreeWalk path = TreeWalk.forPath(repository, relative, root)) {
                if (path == null || !path.isSubtree()) {
                    throw invalid("The module folder is missing from the selected commit.");
                }
                return path.getObjectId(0);
            }
        }
    }

    private static boolean safePath(String path) {
        if (path.indexOf('\\') >= 0 || path.indexOf(':') >= 0 || path.chars().anyMatch(Character::isISOControl)) {
            return false;
        }
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.endsWith(".") || segment.endsWith(" ") || ".git".equalsIgnoreCase(segment)) {
                return false;
            }
        }
        return true;
    }

    // Fail instead of silently changing the reviewed tree. Terraform example inputs can still be
    // committed deliberately, so a publisher must review the module for other sensitive content.
    private static boolean containsLocalState(String path) {
        for (String segment : path.toLowerCase(Locale.ROOT).split("/")) {
            if (segment.equals(".terraform") || segment.equals(".terraform.d")
                    || segment.equals(".terraformrc") || segment.equals("terraform.rc")
                    || segment.equals(".tofurc") || segment.equals("tofu.rc")
                    || segment.equals("credentials.tfrc.json") || segment.endsWith(".tfstate")
                    || segment.contains(".tfstate.")) {
                return true;
            }
        }
        return false;
    }

    private static String digest(Path archive) throws IOException {
        try (var in = Files.newInputStream(archive)) {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[32768];
            int bytes;
            while ((bytes = in.read(buffer)) != -1) {
                sha256.update(buffer, 0, bytes);
            }
            return HexFormat.of().formatHex(sha256.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, message);
    }

    private static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE,
                "A preview can contain at most 4096 files and the ZIP must fit in 32 MiB.");
    }
}
