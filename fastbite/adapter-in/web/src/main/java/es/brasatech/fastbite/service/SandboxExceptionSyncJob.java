package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.platform.SandboxExceptionSyncService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Objects;

/**
 * Retries pending production -> sandbox admin exception syncs in the background
 * (or on demand via {@code /internal/jobs/run}).
 */
@Component
public class SandboxExceptionSyncJob {

    private final SandboxExceptionSyncService syncService;
    private final boolean inProcess;

    public SandboxExceptionSyncJob(
            SandboxExceptionSyncService syncService,
            @Value("${fastbite.jobs.in-process:true}") boolean inProcess) {
        this.syncService = Objects.requireNonNull(syncService, "syncService");
        this.inProcess = inProcess;
    }

    @Scheduled(fixedDelayString = "${fastbite.sandbox.exception-sync-delay:PT1M}")
    public void scheduledRun() {
        if (!inProcess) {
            return;
        }
        run();
    }

    public int run() {
        return syncService.sendDue();
    }

    public int run(Instant deadline) {
        return syncService.sendDue(deadline);
    }
}
