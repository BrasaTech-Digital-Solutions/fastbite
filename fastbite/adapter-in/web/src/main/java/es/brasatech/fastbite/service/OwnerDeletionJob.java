package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.platform.OwnerDeletionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Erases owner accounts whose undo window has elapsed and whose locations have all been erased (J59).
 */
@Component
public class OwnerDeletionJob {

    private static final Logger log = LoggerFactory.getLogger(OwnerDeletionJob.class);

    private final OwnerDeletionService ownerDeletionService;
    private final boolean inProcess;

    @Autowired
    public OwnerDeletionJob(
            OwnerDeletionService ownerDeletionService,
            @Value("${fastbite.jobs.in-process:true}") boolean inProcess) {
        this.ownerDeletionService = ownerDeletionService;
        this.inProcess = inProcess;
    }

    @Scheduled(initialDelayString = "${fastbite.locations.erase-delay:PT10M}",
            fixedDelayString = "${fastbite.locations.erase-delay:PT10M}")
    public void eraseScheduled() {
        if (!inProcess) {
            return;
        }
        run();
    }

    public int run() {
        try {
            return ownerDeletionService.eraseDueOwners();
        } catch (RuntimeException e) {
            log.warn("Owner account erase job failed: {}", e.getMessage());
            return 0;
        }
    }
}
