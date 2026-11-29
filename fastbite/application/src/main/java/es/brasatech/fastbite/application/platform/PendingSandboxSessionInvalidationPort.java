package es.brasatech.fastbite.application.platform;

import java.time.Instant;
import java.util.List;

/**
 * Persists pending production -> sandbox owner session invalidations (J61) when an owner
 * changes or resets their password in production and the immediate sandbox call fails.
 */
public interface PendingSandboxSessionInvalidationPort {

    record PendingInvalidation(
            String ownerUsername,
            int attempts,
            Instant nextAttemptAt,
            String lastError) {
    }

    void enqueue(String ownerUsername, String lastError, Instant now, Instant nextAttemptAt);

    List<PendingInvalidation> due(Instant now, int limit);

    boolean claim(String ownerUsername, Instant now, Instant staleBefore);

    void markDone(String ownerUsername);

    void reschedule(String ownerUsername, int attempts, Instant nextAttemptAt, String lastError, Instant now);

    default long countPending() {
        return 0L;
    }
}
