package es.brasatech.fastbite.application.platform;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Durable retry queue for mirroring production admin exceptions (upsert/remove) to a linked sandbox
 * when the immediate link call fails.
 */
public interface PendingSandboxExceptionSyncPort {

    enum Action {
        UPSERT,
        REMOVE
    }

    record PendingSync(
            UUID exceptionId,
            Action action,
            int attempts,
            Instant nextAttemptAt,
            String lastError) {
    }

    void enqueue(UUID exceptionId, Action action, String lastError, Instant now, Instant nextAttemptAt);

    List<PendingSync> due(Instant now, int limit);

    boolean claim(UUID exceptionId, Instant now, Instant staleBefore);

    void reschedule(UUID exceptionId, int attempts, Instant nextAttemptAt, String lastError, Instant now);

    void markDone(UUID exceptionId);

    default long countPending() {
        return 0L;
    }
}
