package io.terrakube.api.rs.provider.documentation;

import com.yahoo.elide.annotation.CreatePermission;
import com.yahoo.elide.annotation.DeletePermission;
import com.yahoo.elide.annotation.Include;
import com.yahoo.elide.annotation.ReadPermission;
import com.yahoo.elide.annotation.UpdatePermission;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;

import java.sql.Types;
import java.util.UUID;

/** One page of a documentation set: Markdown without its frontmatter. Removed only together with its set. */
@ReadPermission(expression = "team view provider documentation page")
@CreatePermission(expression = "NONE")
@UpdatePermission(expression = "NONE")
@DeletePermission(expression = "NONE")
@Include(rootLevel = false)
@Getter
@Setter
@Entity(name = "provider_documentation_page")
public class ProviderDocumentationPage {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne
    private ProviderDocumentation documentation;

    @Enumerated(EnumType.STRING)
    @Column(name = "kind")
    private ProviderDocumentationKind kind;

    @Column(name = "slug")
    private String slug;

    @Column(name = "title")
    private String title;

    @Column(name = "subcategory")
    private String subcategory;

    @Column(name = "description")
    private String description;

    @Column(name = "content")
    private String content;
}
