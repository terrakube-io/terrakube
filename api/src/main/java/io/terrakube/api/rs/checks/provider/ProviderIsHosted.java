package io.terrakube.api.rs.checks.provider;

import com.yahoo.elide.annotation.SecurityCheck;
import com.yahoo.elide.core.security.ChangeSpec;
import com.yahoo.elide.core.security.RequestScope;
import com.yahoo.elide.core.security.checks.OperationCheck;
import io.terrakube.api.rs.provider.Provider;

import java.util.Optional;

/**
 * True when the row belongs to a hosted provider. Rows of a hosted provider are written by the publish service only;
 * permissions use {@code NOT <rule>} to keep every Elide client, internal tokens included, from creating or altering
 * them. A row without a provider yet is not hosted: the create permission is checked again at commit. (The rule is
 * phrased positively because {@code not} is an operator in Elide's expression grammar.)
 */
@SecurityCheck(ProviderIsHosted.RULE)
public class ProviderIsHosted extends OperationCheck<Provider> {

    public static final String RULE = "provider is hosted";

    @Override
    public boolean ok(Provider entity, RequestScope requestScope, Optional<ChangeSpec> optional) {
        Provider provider = entity == null ? null : entity;
        return provider != null && provider.isHosted();
    }
}
