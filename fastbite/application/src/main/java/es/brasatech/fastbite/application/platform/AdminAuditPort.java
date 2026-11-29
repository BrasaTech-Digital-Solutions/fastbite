package es.brasatech.fastbite.application.platform;

import es.brasatech.fastbite.domain.tenant.AdminAuditEntry;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Unified audit trail of platform-admin actions.
 */
public interface AdminAuditPort {

    void record(AdminAuditEntry entry);

    default void record(
            String adminUsername,
            String actionType,
            String targetOwner,
            String targetTenant,
            String summaryOld,
            String summaryNew,
            String reason,
            Instant now) {
        record(new AdminAuditEntry(
                UUID.randomUUID(),
                adminUsername,
                actionType,
                targetOwner,
                targetTenant,
                summaryOld,
                summaryNew,
                reason,
                now));
    }

    /**
     * Lists up to {@code limit} (capped at 200) most recent audit entries, optionally filtered
     * by admin username, target owner, or target location.
     */
    List<AdminAuditEntry> listRecent(String adminFilter, String ownerFilter, String tenantFilter, int limit);
}
