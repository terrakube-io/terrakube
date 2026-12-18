package io.terrakube.api.rs.workspace.favorite;

import com.yahoo.elide.annotation.*;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;
import io.terrakube.api.rs.hooks.workspace.WorkspaceFavoriteOwnerHook;
import io.terrakube.api.rs.workspace.Workspace;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;

import java.sql.Types;
import java.util.UUID;

/**
 * A workspace a user starred. Each user reads and deletes only their own: userId is always the caller's email
 * (WorkspaceFavoriteOwnerHook), and a favorite is never changed, only created and deleted.
 */
@ReadPermission(expression = "workspace favorite owner")
@CreatePermission(expression = "team view workspace favorite")
@UpdatePermission(expression = "Prefab.Role.None")
@DeletePermission(expression = "workspace favorite owner")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.CREATE, phase = LifeCycleHookBinding.TransactionPhase.PRESECURITY, hook = WorkspaceFavoriteOwnerHook.class)
@Paginate(defaultPageSize = 10000, maxPageSize = 10000)
@Include(rootLevel = false)
@Getter
@Setter
@Entity(name = "workspace_favorite")
public class WorkspaceFavorite extends GenericAuditFields {
    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "user_id")
    private String userId;

    @ManyToOne
    @JoinColumn(name = "workspace_id")
    private Workspace workspace;
}
