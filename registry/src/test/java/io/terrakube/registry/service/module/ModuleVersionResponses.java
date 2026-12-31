package io.terrakube.registry.service.module;

import java.util.List;

/** Answers of the API to {@link RegistryModuleClient#search}. */
final class ModuleVersionResponses {

    static final String ROW = "4d85165f-0e99-4d45-bdcc-6b6bf4577f27";
    static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";

    private ModuleVersionResponses() {
    }

    static RegistryModuleClient.Version version(String id, String commit, String status) {
        return version(id, commit, status, "v1.0.0");
    }

    static RegistryModuleClient.Version version(String id, String commit, String status, String gitTag) {
        return new RegistryModuleClient.Version(id, "1.0.0", commit, gitTag, status, null);
    }

    static RegistryModuleClient.SearchResponse response(String organization, String module, String folder,
            RegistryModuleClient.Version... versions) {
        return new RegistryModuleClient.SearchResponse(new RegistryModuleClient.SearchData(connection(
                new RegistryModuleClient.Organization(organization, connection(
                        new RegistryModuleClient.Module(module, "aws", folder, connection(versions)))))));
    }

    @SafeVarargs
    private static <T> RegistryModuleClient.Connection<T> connection(T... nodes) {
        return new RegistryModuleClient.Connection<>(
                List.of(nodes).stream().map(RegistryModuleClient.Edge::new).toList());
    }
}
