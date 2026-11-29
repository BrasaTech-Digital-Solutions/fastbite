package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.platform.SandboxOwnerDeletionSyncService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Retries pending production -> sandbox owner-account deletion syncs (HIDE, UNDO, ERASE).
 */
@Component
public class SandboxOwnerDeletionSyncJob {

    private static final Logger log = LoggerFactory.getLogger(SandboxOwnerDeletionSyncJob.class);

    private final SandboxOwnerDeletionSyncService syncService;
    private final boolean inProcess;

    @Autowired
    public SandboxOwnerDeletionSyncJob(
            SandboxOwnerDeletionSyncService syncService,
            @Value("${fastbite.jobs.in-process:true}") boolean inProcess) {
        this.syncService = syncService;
        this.inProcess = inProcess;
    }

    @Scheduled(initialDelayString = "${fastbite.link.provision-delay:PT15S}",
            fixedDelayString = "${fastbite.link.provision-delay:PT15S}")
    public void syncScheduled() {
        if (!inProcess) {
            return;
        }
        run(null);
    }

    public int run(Instant deadline) {
        if (!syncService.active()) {
            return 0;
        }
        try {
            return syncService.retryDue(deadline);
        } catch (RuntimeException e) {
            log.warn("Pending sandbox owner deletion sync failed: {}", e.getMessage());
            return 0;
        }
    }
}
