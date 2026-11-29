package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;
import java.util.UUID;

/**
 * Immutable audit record of a platform-admin action.
 */
public record AdminAuditEntry(
        UUID id,
        String adminUsername,
        String actionType,
        String targetOwner,
        String targetTenant,
        String summaryOld,
        String summaryNew,
        String reason,
        Instant createdAt) {
}
