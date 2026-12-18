package io.terrakube.api.rs.checks.workspace;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.rs.workspace.favorite.WorkspaceFavorite;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Optional;

@Slf4j
@SecurityCheck(TeamViewWorkspaceFavorite.RULE)
public class TeamViewWorkspaceFavorite extends OperationCheck<WorkspaceFavorite> {

    public static final String RULE = "team view workspace favorite";

    @Autowired
    private WorkspaceCheckSupport workspaceCheckSupport;

    @Override
    public boolean ok(WorkspaceFavorite favorite, RequestScope requestScope, Optional<ChangeSpec> optional) {
        if (favorite == null) {
            return false;
        }
        log.debug("team view workspace favorite {}", favorite.getId());
        return workspaceCheckSupport.canViewWorkspace(favorite.getWorkspace(), requestScope);
    }
}
