package io.terrakube.api.rs.vcs;

import java.sql.Types;
import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import io.terrakube.api.plugin.security.audit.GenericAuditFields;

import com.yahoo.elide.annotation.CreatePermission;
import com.yahoo.elide.annotation.DeletePermission;
import com.yahoo.elide.annotation.Include;
import com.yahoo.elide.annotation.ReadPermission;
import com.yahoo.elide.annotation.UpdatePermission;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity(name = "github_app_token")
@Include(rootLevel = true)
@ReadPermission(expression = "user is a registry service")
@CreatePermission(expression = "NONE")
@UpdatePermission(expression = "NONE")
@DeletePermission(expression = "NONE")
public class GitHubAppToken extends GenericAuditFields {
    @Id
    @JdbcTypeCode(Types.VARCHAR)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @JdbcTypeCode(Types.VARCHAR)
    @Column(name = "vcs_id", nullable = false)
    private UUID vcsId;

    @Column(name = "owner")
    private String owner;

    @Column(name = "installation_id")
    private String installationId;

    @ReadPermission(expression = "read github app installation token")
    @Column(name = "token")
    private String token;

    @Column(name = "app_id")
    private String appId;

    @Column(name = "expires_at")
    private Instant expiresAt;
}
