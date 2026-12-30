package io.terrakube.api.plugin.state;

import io.terrakube.api.plugin.state.model.state.StateModel;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class StateLogRedactionTest {
    @Test
    void stringRepresentationDoesNotContainStateOrDownloadLinks() {
        var model = new StateModel();
        model.setAttributes(Map.of("state", "synthetic-state-marker",
                "hosted-state-download-url", "https://example.invalid/synthetic-ticket"));
        assertThat(model.toString()).doesNotContain("synthetic-state-marker", "synthetic-ticket");
        assertThat(model.getAttributes()).containsEntry("state", "synthetic-state-marker");
    }
}
