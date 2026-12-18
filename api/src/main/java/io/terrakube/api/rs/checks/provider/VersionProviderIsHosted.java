package io.terrakube.api.rs.checks.provider;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.rs.provider.Provider;
import io.terrakube.api.rs.provider.implementation.Version;

import java.util.Optional;

/**
 * True when the row belongs to a hosted provider. Rows of a hosted provider are written by the publish service only;
 * permissions use {@code NOT <rule>} to keep every Elide client, internal tokens included, from creating or altering
 * them. A row without a provider yet is not hosted: the create permission is checked again at commit. (The rule is
 * phrased positively because {@code not} is an operator in Elide's expression grammar.)
 */
@SecurityCheck(VersionProviderIsHosted.RULE)
public class VersionProviderIsHosted extends OperationCheck<Version> {

    public static final String RULE = "version provider is hosted";

    @Override
    public boolean ok(Version entity, RequestScope requestScope, Optional<ChangeSpec> optional) {
        Provider provider = entity == null ? null : entity.getProvider();
        return provider != null && provider.isHosted();
    }
}
