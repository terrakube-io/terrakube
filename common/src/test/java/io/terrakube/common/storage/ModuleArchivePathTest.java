package io.terrakube.common.storage;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModuleArchivePathTest {

    private static final String ROW = "4d85165f-0e99-4d45-bdcc-6b6bf4577f27";
    private static final String OTHER_ROW = "25778e8a-6989-4792-9f38-17bb3f09543b";
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    private static final String OTHER_COMMIT = "fedcba9876543210fedcba9876543210fedcba98";

    @Test
    void rowCommitAndFolderEachChangeThePath() {
        String path = ModuleArchivePath.of("1.0.0", ROW, COMMIT, null);

        assertEquals(4, Set.of(path,
                ModuleArchivePath.of("1.0.0", OTHER_ROW, COMMIT, null),
                ModuleArchivePath.of("1.0.0", ROW, OTHER_COMMIT, null),
                ModuleArchivePath.of("1.0.0", ROW, COMMIT, "modules/vpc")).size());
        assertEquals(path, ModuleArchivePath.of("1.0.0", ROW, COMMIT, ""));
    }

    @Test
    void oldArchivesAreBoundToTheirOriginalLocationAndContents() {
        String key = ModuleArchivePath.legacyArchiveKey("org", "vpc", "aws", "1.0.0", ROW, COMMIT, null);
        assertEquals(64, key.length());
        assertEquals(key, ModuleArchivePath.legacyArchiveKey("org", "vpc", "aws", "1.0.0", ROW, COMMIT, ""));
        assertEquals(8, Set.of(key,
                ModuleArchivePath.legacyArchiveKey("other", "vpc", "aws", "1.0.0", ROW, COMMIT, null),
                ModuleArchivePath.legacyArchiveKey("org", "other", "aws", "1.0.0", ROW, COMMIT, null),
                ModuleArchivePath.legacyArchiveKey("org", "vpc", "other", "1.0.0", ROW, COMMIT, null),
                ModuleArchivePath.legacyArchiveKey("org", "vpc", "aws", "2.0.0", ROW, COMMIT, null),
                ModuleArchivePath.legacyArchiveKey("org", "vpc", "aws", "1.0.0", OTHER_ROW, COMMIT, null),
                ModuleArchivePath.legacyArchiveKey("org", "vpc", "aws", "1.0.0", ROW, OTHER_COMMIT, null),
                ModuleArchivePath.legacyArchiveKey("org", "vpc", "aws", "1.0.0", ROW, COMMIT, "nested")).size());
        assertNull(ModuleArchivePath.legacyArchiveKey("org", "vpc", "aws", "1.0.0", ROW, "0000000", null));
        assertNull(ModuleArchivePath.legacyArchiveKey("org", "vpc", "aws", "1.0.0", "x".repeat(36), COMMIT, null));
    }

    @Test
    void theFoldersTheApiDeletesHoldTheArchive() {
        String path = ModuleArchivePath.of("1.0.0", ROW, COMMIT, "modules/vpc");

        assertTrue(path.startsWith(ModuleArchivePath.ofCommit("1.0.0", ROW, COMMIT) + "/"));
        assertTrue(path.startsWith(ModuleArchivePath.ofVersion("1.0.0", ROW) + "/"));
    }

    @Test
    void valuesThatAreNoIdNeverReachThePath() {
        String withoutCommit = ModuleArchivePath.of("1.0.0", ROW, null, null);

        assertEquals(withoutCommit, ModuleArchivePath.of("1.0.0", ROW, "../../other", null));
        assertEquals(withoutCommit, ModuleArchivePath.of("1.0.0", ROW, "main", null));
        assertThrows(IllegalArgumentException.class, () -> ModuleArchivePath.of("1.0.0", "../x", COMMIT, null));
    }
}
