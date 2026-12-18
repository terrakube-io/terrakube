package io.terrakube.api.plugin.storage;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryObjectKeyTest {

    @Test
    void acceptsHostedProviderKeysAndPrefixes() {
        assertThat(StorageTypeService.requireRegistryKey("providers/o/p/v/terraform-provider-x_1.0.0_linux_amd64.zip", false))
                .isNotNull();
        assertThat(StorageTypeService.requireRegistryPrefix("providers/o/p/v/")).isEqualTo("providers/o/p/v/");
        assertThat(StorageTypeService.requireRegistryPrefix("providers/o/p/")).isEqualTo("providers/o/p/");
    }

    @Test
    void refusesAnythingOutsideOrMalformed() {
        for (String prefix : new String[]{"", "/", "providers/", "registry/o/", "providers/o", "providers//p/",
                "providers/../registry/", "providers/o/./", "../providers/o/", "providers\\o/", "providers/o/", "providers/o/p/v/x/"}) {
            assertThatThrownBy(() -> StorageTypeService.requireRegistryPrefix(prefix))
                    .as(prefix).isInstanceOf(IllegalArgumentException.class);
        }
        for (String key : new String[]{"providers/o/p/v/", "mirror/x", "providers/o/../../etc/passwd", "providers/o/p/v/f\\g", "providers/o/p/f.zip", "providers/o/p/v/w/f.zip"}) {
            assertThatThrownBy(() -> StorageTypeService.requireRegistryKey(key, false))
                    .as(key).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
