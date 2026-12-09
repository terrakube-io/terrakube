package io.terrakube.api.rs.hooks.project;

import java.util.Optional;

import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.core.exceptions.BadRequestException;
import com.yahoo.elide.core.lifecycle.LifeCycleHook;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;

import io.terrakube.api.rs.project.Project;
import io.terrakube.api.rs.validation.ResourceNameValidator;

/**
 * Validates project names before flush on create and name updates so invalid names return HTTP 400.
 */
public class ProjectNameValidationHook implements LifeCycleHook<Project> {

    @Override
    public void execute(LifeCycleHookBinding.Operation operation,
            LifeCycleHookBinding.TransactionPhase transactionPhase, Project project, RequestScope requestScope,
            Optional<ChangeSpec> changeSpec) {
        if (transactionPhase != LifeCycleHookBinding.TransactionPhase.PREFLUSH) {
            return;
        }
        // An empty ChangeSpec on UPDATE means the hook was invoked without field-level change details;
        // skip validation so unrelated updates on legacy project names are not rejected.
        if (operation == LifeCycleHookBinding.Operation.CREATE
                || (operation == LifeCycleHookBinding.Operation.UPDATE
                        && changeSpec.isPresent()
                        && "name".equals(changeSpec.get().getFieldName()))) {
            ResourceNameValidator.validateProjectName(project.getName()).ifPresent(error -> {
                throw new BadRequestException(error);
            });
        }
    }
}
