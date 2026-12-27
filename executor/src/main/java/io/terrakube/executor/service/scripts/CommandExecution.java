package io.terrakube.executor.service.scripts;

import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.scripts.bash.ProcessLauncher;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

public interface CommandExecution {
    boolean execute(TerraformJob terraformJob, String command, File terraformWorkingDir, Consumer<String> output);

    static int launch(ProcessLauncher launcher, TerraformJob job, WorkspaceSecurity security)
            throws IOException, ExecutionException, InterruptedException {
        // Approval rejection hooks and other step hooks keep their existing credentials.
        var config = "customScripts".equals(job.getType()) ? security.initCredentials(job) : null;
        try {
            if (config != null) launcher.setEnvironmentVariable("TF_CLI_CONFIG_FILE", config.toString());
            return launcher.launch().get();
        } finally {
            if (config != null) Files.deleteIfExists(config);
        }
    }
}
