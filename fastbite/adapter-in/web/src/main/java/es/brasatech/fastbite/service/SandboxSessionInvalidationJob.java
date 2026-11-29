package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.platform.SandboxSessionInvalidationService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Objects;

/**
 * Retries pending production -> sandbox owner session invalidations (J61).
 */
@Component
public class SandboxSessionInvalidationJob {

    private final SandboxSessionInvalidationService service;
    private final boolean inProcess;

    public SandboxSessionInvalidationJob(
            SandboxSessionInvalidationService service,
            @Value("${fastbite.jobs.in-process:true}") boolean inProcess) {
        this.service = Objects.requireNonNull(service, "service");
        this.inProcess = inProcess;
    }

    @Scheduled(
            initialDelayString = "${fastbite.link.provision-delay:PT15S}",
            fixedDelayString = "${fastbite.link.provision-delay:PT15S}")
    public void scheduled() {
        if (inProcess) {
            run();
        }
    }

    public int run() {
        return service.sendDue();
    }

    public int run(Instant deadline) {
        return service.sendDue(deadline);
    }
}
