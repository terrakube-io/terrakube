package io.terrakube.api.plugin.module.preview;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

import static io.terrakube.api.plugin.module.preview.ModulePreviewTransactions.version;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModulePreviewTransactionsTest {
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";

    @Test
    void onlyTheLabelAndPinnedCommitSuffixAppearInThePrerelease() {
        assertThat(version("fix/module_X.1", "0.12.123456789", "fix-7", COMMIT))
                .isEqualTo("0.12.123456789-preview.fix-7.g0123456789ab");
        assertThat(version("1", "0.0.0", "x", COMMIT)).isEqualTo("0.0.0-preview.x.g0123456789ab");
        assertThat(version("b".repeat(128), "12345.12345.12345", "a".repeat(24), COMMIT)).hasSize(64);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"refs/heads/dev", "-a", "_x", "/start", "trailing/", ".secret", "x/.hidden",
            "x.lock/y", "branch.lock", "trailing.", "a..b", "a//b", "a@b", "x:y", "release candidate", "é", "x\n"})
    void rejectsInvalidBranchNames(String branch) {
        invalid(branch, "0.1.0", "test", COMMIT);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"1", "1.2", "1.2.3.4", "v0.0.1", "01.0.0", "1.02.0", "1.1.00", "1.0.0+build",
            "1.0.0-alpha", "1.2.1234567890"})
    void rejectsNonCanonicalBaseVersions(String base) {
        invalid("feature", base, "test", COMMIT);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"0", "9branch", "mixedCase", "-start", "end-", "with_underscore", "label.each", "a b"})
    void rejectsInvalidLabels(String label) {
        invalid("dev", "1.2.3", label, COMMIT);
    }

    @Test
    void refusesOversizedInputsAndShortOrNonCanonicalCommits() {
        invalid("b".repeat(129), "1.2.3", "dev", COMMIT);
        invalid("dev", "1.2.3", "a".repeat(25), COMMIT);
        invalid("dev", "123456.12345.12345", "a".repeat(24), COMMIT);
        invalid("dev", "1.2.3", "dev", null);
        invalid("dev", "1.2.3", "dev", COMMIT.substring(0, 12));
        invalid("dev", "1.2.3", "dev", COMMIT.toUpperCase());
        invalid("dev", "1.2.3", "dev", "g".repeat(40));
        invalid("dev", "1.2.3", "dev", "a".repeat(41));
    }

    private void invalid(String branch, String base, String label, String commit) {
        assertThatThrownBy(() -> version(branch, base, label, commit))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(400));
    }
}
