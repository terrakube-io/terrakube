package io.terrakube.api.plugin.provider.publish;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderPublishChecksumsFileTest {

    private static final String A = "a".repeat(64);
    private static final String B = "B".repeat(64);

    private static ChecksumsFile parse(String text) {
        return ChecksumsFile.parse(text.getBytes(StandardCharsets.UTF_8), "terraform-provider-x_1.0.0_SHA256SUMS");
    }

    @Test
    void sha256sumOutputParses() {
        ChecksumsFile file = parse(A + "  terraform-provider-x_1.0.0_linux_amd64.zip\n"
                + B + " *terraform-provider-x_1.0.0_manifest.json\n");
        assertThat(file.entries()).hasSize(2);
        assertThat(file.sha256For("terraform-provider-x_1.0.0_linux_amd64.zip")).contains(A);
        assertThat(file.sha256For("terraform-provider-x_1.0.0_manifest.json")).contains("b".repeat(64));
        assertThat(file.sha256For("terraform-provider-x_1.0.0_Linux_amd64.zip")).isEmpty();
    }

    @Test
    void windowsLineEndingsAndBlankLinesAreTolerated() {
        assertThat(parse(A + "  f.zip\r\n\r\n").entries()).containsOnlyKeys("f.zip");
    }

    @Test
    void malformedFilesAreRefused() {
        for (String text : new String[]{"", "\n\n", "abc  f.zip\n", A + "\n", A + "  f.zip extra\n",
                A + "  f.zip\n" + B + "  f.zip\n", A + "  fé.zip\n"}) {
            assertThatThrownBy(() -> parse(text))
                    .as(text)
                    .isInstanceOf(ProviderPublishException.class)
                    .extracting("code").isEqualTo("invalid_checksums_file");
        }
    }

    @Test
    void textIsKeptAsUploaded() {
        String text = A + "  f.zip\n";
        assertThat(parse(text).text()).isEqualTo(text);
    }
}
