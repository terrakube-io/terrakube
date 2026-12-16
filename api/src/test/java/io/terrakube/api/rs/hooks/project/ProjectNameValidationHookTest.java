package io.terrakube.api.rs.hooks.project;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.yahoo.elide.annotation.LifeCycleHookBinding.Operation;
import com.yahoo.elide.annotation.LifeCycleHookBinding.TransactionPhase;
import com.yahoo.elide.core.exceptions.BadRequestException;
import com.yahoo.elide.core.security.ChangeSpec;

import io.terrakube.api.rs.project.Project;

class ProjectNameValidationHookTest {

    private final ProjectNameValidationHook hook = new ProjectNameValidationHook();

    private static Project project(String name) {
        Project project = new Project();
        project.setId(UUID.randomUUID());
        project.setName(name);
        return project;
    }

    @Test
    void createPreflushAcceptsValidNamesIncludingInternalSpaces() {
        assertThatCode(() -> hook.execute(Operation.CREATE, TransactionPhase.PREFLUSH, project("Platform Core"), null,
                Optional.empty())).doesNotThrowAnyException();
        assertThatCode(() -> hook.execute(Operation.CREATE, TransactionPhase.PREFLUSH, project("team-alpha_1"), null,
                Optional.empty())).doesNotThrowAnyException();
    }

    @Test
    void createPreflushRejectsInvalidOrOverlongNames() {
        for (String badName : new String[] {"core:prod", "core.prod", " leading", "trailing ", " ", "a".repeat(257)}) {
            assertThatThrownBy(() -> hook.execute(Operation.CREATE, TransactionPhase.PREFLUSH, project(badName), null,
                    Optional.empty()))
                    .isInstanceOf(BadRequestException.class);
        }
    }

    @Test
    void updatePreflushValidatesOnlyWhenNameChangeSpecIsPresent() {
        Project legacy = project("legacy.project");

        assertThatCode(() -> hook.execute(Operation.UPDATE, TransactionPhase.PREFLUSH, legacy, null,
                Optional.of(new ChangeSpec(null, "description", "old", "new"))))
                .doesNotThrowAnyException();

        assertThatCode(() -> hook.execute(Operation.UPDATE, TransactionPhase.PREFLUSH, legacy, null,
                Optional.empty()))
                .doesNotThrowAnyException();

        assertThatCode(() -> hook.execute(Operation.UPDATE, TransactionPhase.PRECOMMIT, legacy, null,
                Optional.of(new ChangeSpec(null, "name", "old", "legacy.project"))))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> hook.execute(Operation.UPDATE, TransactionPhase.PREFLUSH, project("bad:name"), null,
                Optional.of(new ChangeSpec(null, "name", "legacy.project", "bad:name"))))
                .isInstanceOf(BadRequestException.class);
    }
}
