package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;

/**
 * Last recorded execution of an internal scheduled job from {@code /internal/jobs/run}.
 */
public record JobRunRecord(
        String jobName,
        Instant lastRunAt,
        String lastStatus,
        String lastSummary,
        String lastError,
        long durationMs) {

    public boolean failed() {
        return "ERROR".equalsIgnoreCase(lastStatus);
    }
}
