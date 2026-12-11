package io.terrakube.api.rs.provider.documentation;

import com.yahoo.elide.annotation.CreatePermission;
import com.yahoo.elide.annotation.DeletePermission;
import com.yahoo.elide.annotation.Include;
import com.yahoo.elide.annotation.LifeCycleHookBinding;
import com.yahoo.elide.annotation.ReadPermission;
import com.yahoo.elide.annotation.UpdatePermission;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;
import io.terrakube.api.rs.hooks.provider.ProviderDocumentationManageHook;
import io.terrakube.api.rs.hooks.provider.ProviderParentGuardHook;
import io.terrakube.api.rs.provider.implementation.Version;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OneToOne;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;

import java.sql.Types;
import java.util.List;
import java.util.UUID;

/**
 * The documentation of one hosted provider version. Written by the publish service only (it replaces the whole set
 * in one transaction); readers fetch this row for the navigation and then one page at a time.
 */
@ReadPermission(expression = "team view provider documentation")
@CreatePermission(expression = "NONE")
@UpdatePermission(expression = "NONE")
@DeletePermission(expression = "team manage provider documentation")
@LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.DELETE, phase = LifeCycleHookBinding.TransactionPhase.POSTCOMMIT, hook = ProviderDocumentationManageHook.class)
@Include(rootLevel = false)
@Getter
@Setter
@Entity(name = "provider_documentation")
public class ProviderDocumentation extends GenericAuditFields {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    // Updatable by managers only because Elide clears it while it deletes the set; moving is refused.
    @UpdatePermission(expression = "team manage provider documentation")
    @LifeCycleHookBinding(operation = LifeCycleHookBinding.Operation.UPDATE, phase = LifeCycleHookBinding.TransactionPhase.PRESECURITY, hook = ProviderParentGuardHook.class)
    @OneToOne(mappedBy = "documentation")
    private Version version;

    // JSON array of {kind, slug, title, subcategory}, sorted by kind, subcategory and title.
    @Column(name = "navigation")
    private String navigation;

    @Column(name = "page_count")
    private int pageCount;

    @Column(name = "total_bytes")
    private long totalBytes;

    @OneToMany(mappedBy = "documentation", cascade = CascadeType.REMOVE)
    private List<ProviderDocumentationPage> page;
}
