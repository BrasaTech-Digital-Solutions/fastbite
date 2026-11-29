package es.brasatech.fastbite.application.platform;

import es.brasatech.fastbite.domain.tenant.PendingOwnerDeletion;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence port for owner-account deletion lifecycle (J59/J63).
 */
public interface OwnerDeletionPort {

    boolean ownerExists(String ownerUsername);

    Optional<PendingOwnerDeletion> findPending(String ownerUsername);

    List<PendingOwnerDeletion> listPending();

    void scheduleDeletion(String ownerUsername, String requestedBy, String reason, Instant requestedAt, Instant eraseAfter);

    /**
     * Conditionally cancels a pending owner deletion only when {@code erase_after > now} and no active
     * erase claim is held ({@code claim_expires_at IS NULL OR claim_expires_at <= now}).
     *
     * @return {@code true} if the pending deletion was cancelled, {@code false} if the undo window expired or erase is already claimed
     */
    boolean cancelDeletion(String ownerUsername, Instant now);

    List<PendingOwnerDeletion> dueForErase(Instant now, int limit);

    boolean claimForErase(String ownerUsername, String claimToken, Instant now, Instant leaseUntil);

    void releaseClaim(String ownerUsername, String claimToken);

    /**
     * Atomically verifies that the claimed pending deletion row still exists with {@code claimToken}
     * and {@code erased_at IS NULL}, marks it erased, and deletes the owner's {@code public.users} row
     * and platform-level metadata in the same transaction.
     *
     * @return {@code true} if the claim was still valid and the owner was erased
     */
    boolean eraseClaimedOwnerAccount(String ownerUsername, String claimToken, Instant erasedAt);

    /**
     * Deletes the owner's {@code public.users} row and platform-level metadata (used on the sandbox side
     * when production propagates {@code ERASE}). Idempotent: succeeds if the user row is already absent.
     */
    void eraseOwnerAccount(String ownerUsername);

    /**
     * Records the highest {@code UNDO} sequence seen on the sandbox for this owner so older in-flight
     * {@code HIDE} messages arriving late are ignored.
     */
    default void recordSandboxUndoWatermark(String ownerUsername, long seq, Instant now) {
    }

    /**
     * Returns the highest {@code UNDO} sequence recorded on the sandbox for this owner, or {@code 0}.
     */
    default long findSandboxUndoWatermark(String ownerUsername) {
        return 0L;
    }
}
