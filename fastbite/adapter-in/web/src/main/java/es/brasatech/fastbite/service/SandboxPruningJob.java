package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Periodically evaluates never-promoted sandbox locations for inactivity or promotion deadlines.
 * No-op in production.
 */
@Component
public class SandboxPruningJob {

    private final SandboxPruningService pruning;
    private final boolean inProcess;

    public SandboxPruningJob(
            SandboxPruningService pruning,
            @Value("${fastbite.jobs.in-process:true}") boolean inProcess) {
        this.pruning = pruning;
        this.inProcess = inProcess;
    }

    @Scheduled(
            initialDelayString = "${fastbite.sandbox.pruning-delay:PT15M}",
            fixedDelayString = "${fastbite.sandbox.pruning-delay:PT15M}")
    public void scheduled() {
        if (inProcess) {
            run();
        }
    }

    public SandboxPruningService.RunSummary run() {
        return pruning.runBatch();
    }

    public SandboxPruningService.RunSummary run(Instant deadline) {
        return pruning.runBatch(SandboxPruningService.DEFAULT_BATCH_SIZE, deadline);
    }
}
