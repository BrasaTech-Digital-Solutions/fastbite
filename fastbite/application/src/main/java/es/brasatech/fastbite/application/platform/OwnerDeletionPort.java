package es.brasatech.fastbite.application.platform;

import es.brasatech.fastbite.domain.tenant.PendingOwnerDeletion;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence port for owner-account deletion lifecycle (J59).
 */
public interface OwnerDeletionPort {

    boolean ownerExists(String ownerUsername);

    Optional<PendingOwnerDeletion> findPending(String ownerUsername);

    List<PendingOwnerDeletion> listPending();

    void scheduleDeletion(String ownerUsername, String requestedBy, String reason, Instant requestedAt, Instant eraseAfter);

    void cancelDeletion(String ownerUsername);

    List<PendingOwnerDeletion> dueForErase(Instant now, int limit);

    boolean claimForErase(String ownerUsername, String claimToken, Instant now, Instant leaseUntil);

    void releaseClaim(String ownerUsername, String claimToken);

    /**
     * Invalidates active Spring Sessions for the owner, deletes the owner's {@code public.users}
     * row (cascading roles and freeing both username and email) and platform-level owner metadata.
     * Idempotent: succeeds if the user row is already absent.
     */
    void eraseOwnerAccount(String ownerUsername);

    void markErased(String ownerUsername, Instant erasedAt);
}
