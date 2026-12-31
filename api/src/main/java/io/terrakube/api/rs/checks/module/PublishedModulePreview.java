package io.terrakube.api.rs.checks.module;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.rs.module.ModuleVersion;

import java.util.Optional;

/** A published archive can only be deprecated, removed or restored, never edited or moved. */
@SecurityCheck(PublishedModulePreview.RULE)
public class PublishedModulePreview extends OperationCheck<ModuleVersion> {
    public static final String RULE = "published module preview";

    @Override
    public boolean ok(ModuleVersion version, RequestScope scope, Optional<ChangeSpec> changes) {
        return version == null || version.isPreview();
    }
}
