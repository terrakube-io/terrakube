package io.terrakube.api.rs.workspace.history;

import com.yahoo.elide.annotation.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;
import io.terrakube.api.rs.workspace.Workspace;
import io.terrakube.api.rs.workspace.history.archive.Archive;

import jakarta.persistence.*;

import java.sql.Types;
import java.util.List;
import java.util.UUID;

@Include(rootLevel = false)
@ReadPermission(expression = "team read history OR executor read history OR user is an executor service")
// History.output is a state URL the UI fetches with the user's token, so only the executor service and super
// services may write it; per-job runner tokens may not. The executor daemon reads the state versions of the
// workspace of its job, records one under the name of that job ("executor service create history") and never
// changes one afterwards.
@CreatePermission(expression = "user is a super service OR executor service create history")
@UpdatePermission(expression = "user is a super service")
@DeletePermission(expression = "user is a super service")
@Getter
@Setter
@Entity(name = "history")
public class History extends GenericAuditFields {

    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "job_reference")
    private String jobReference;

    @Column(name = "output")
    private String output;

    @Column(name = "serial")
    private int serial = 1;

    @Column(name = "md5")
    private String md5 = "0";

    @Column(name = "lineage")
    private String lineage = "0";

    @ManyToOne
    private Workspace workspace;

    @Exclude
    @OneToMany(mappedBy = "history")
    private List<Archive> archive;
}
