package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;

/**
 * Pending (or completed) owner account deletion record (J59).
 */
public record PendingOwnerDeletion(
        String ownerUsername,
        String requestedBy,
        String reason,
        Instant requestedAt,
        Instant eraseAfter,
        Instant erasedAt) {

    public boolean pending() {
        return erasedAt == null;
    }
}
