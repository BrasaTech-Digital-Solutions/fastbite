package es.brasatech.fastbite.application.platform;

import java.time.Instant;
import java.util.List;

/**
 * Retry queue for propagating owner-account deletion actions (HIDE, UNDO, ERASE) from production
 * to a linked sandbox over the signed link.
 */
public interface PendingSandboxOwnerDeletionPort {

    enum Action {
        HIDE,
        UNDO,
        ERASE
    }

    record PendingOwnerSync(
            String ownerUsername,
            Action action,
            Instant eraseAfter,
            int attempts,
            Instant nextAttemptAt,
            String lastError) {
    }

    void enqueue(String ownerUsername, Action action, Instant eraseAfter, String lastError, Instant now, Instant nextAttemptAt);

    List<PendingOwnerSync> due(Instant now, int limit);

    boolean claim(String ownerUsername, Instant now, Instant staleBefore);

    void markDone(String ownerUsername);

    void reschedule(String ownerUsername, int attempts, Instant nextAttemptAt, String lastError, Instant now);

    default long countPending() {
        return 0L;
    }
}
