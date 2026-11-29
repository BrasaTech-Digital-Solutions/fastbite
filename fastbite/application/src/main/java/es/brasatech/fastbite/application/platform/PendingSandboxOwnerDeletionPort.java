package es.brasatech.fastbite.application.platform;

import java.time.Instant;
import java.util.List;

/**
 * Retry queue for propagating owner-account deletion actions (HIDE, UNDO, ERASE) from production
 * to a linked sandbox over the signed link, with claim-token concurrency safety and monotonic sequence ordering.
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
            long seq,
            int attempts,
            Instant nextAttemptAt,
            String lastError) {
    }

    /**
     * Upserts the latest desired action for {@code ownerUsername} and atomically assigns a strictly
     * monotonic database-backed sequence number, returning the exact {@code seq} stored in the database.
     */
    long enqueue(
            String ownerUsername,
            Action action,
            Instant eraseAfter,
            String lastError,
            Instant now,
            Instant nextAttemptAt);

    List<PendingOwnerSync> due(Instant now, int limit);

    boolean claim(String ownerUsername, String claimToken, Instant now, Instant staleBefore);

    boolean markDone(String ownerUsername, String claimToken);

    boolean reschedule(
            String ownerUsername,
            String claimToken,
            int attempts,
            Instant nextAttemptAt,
            String lastError,
            Instant now);

    default long countPending() {
        return 0L;
    }
}
