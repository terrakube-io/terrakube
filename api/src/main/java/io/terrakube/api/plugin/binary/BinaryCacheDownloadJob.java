package io.terrakube.api.plugin.binary;

import lombok.extern.slf4j.Slf4j;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobDataMap;
import org.quartz.JobExecutionContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Deduplicated Quartz job that downloads, checksum-verifies, and stores a requested binary into
 * Terrakube storage.
 */
@Slf4j
@Component
@DisallowConcurrentExecution
public class BinaryCacheDownloadJob implements Job {

    public static final String DATA_TOOL = "tool";
    public static final String DATA_VERSION = "version";
    public static final String DATA_OS = "os";
    public static final String DATA_ARCH = "arch";

    @Autowired
    private BinaryCacheService binaryCacheService;

    @Override
    public void execute(JobExecutionContext context) {
        JobDataMap data = context.getJobDetail().getJobDataMap();
        String tool = data.getString(DATA_TOOL);
        String version = data.getString(DATA_VERSION);
        String os = data.getString(DATA_OS);
        String arch = data.getString(DATA_ARCH);
        binaryCacheService.submitDownloadAsync(tool, version, os, arch);
    }
}
