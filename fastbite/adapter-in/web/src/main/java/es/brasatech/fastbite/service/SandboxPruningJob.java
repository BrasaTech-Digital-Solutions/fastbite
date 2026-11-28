package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;

/**
 * Periodically evaluates never-promoted sandbox locations for inactivity or promotion deadlines.
 * No-op in production.
 */
@Component
public class SandboxPruningJob {

    private final SandboxPruningService pruning;
    private final boolean inProcess;
    private final Clock clock;

    @Autowired
    public SandboxPruningJob(
            SandboxPruningService pruning,
            @Value("${fastbite.jobs.in-process:true}") boolean inProcess) {
        this(pruning, inProcess, Clock.systemUTC());
    }

    public SandboxPruningJob(SandboxPruningService pruning, boolean inProcess, Clock clock) {
        this.pruning = pruning;
        this.inProcess = inProcess;
        this.clock = clock;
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
        return run(clock.instant().plus(VerifactuSubmissionJob.TIME_BUDGET));
    }

    public SandboxPruningService.RunSummary run(Instant deadline) {
        return pruning.runBatch(SandboxPruningService.DEFAULT_BATCH_SIZE, deadline);
    }
}
