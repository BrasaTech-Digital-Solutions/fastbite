package es.brasatech.fastbite.application.tenant;

import java.time.LocalDateTime;

/**
 * Port for inspecting fiscal/paid activity of a tenant location and completely removing a
 * location that has no legal retention obligations (sandbox locations or production locations
 * that have never issued a ticket or recorded a paid order).
 */
public interface TenantDeletionPort {

    /**
     * Returns {@code true} if the tenant schema contains any fiscal ticket, any VERI*FACTU
     * billing record, or any paid/refunded order.
     */
    boolean hasFiscalOrPaidActivity(String tenantId);

    /**
     * Returns {@code true} if the tenant schema contains any order created in the given
     * day window that is still in progress (neither completed/cancelled nor delivered and paid,
     * excluding abandoned unpaid online takeaway drafts).
     */
    default boolean hasOrdersInProgressToday(String tenantId, LocalDateTime todayStart, LocalDateTime tomorrowStart) {
        return false;
    }

    /**
     * Returns {@code true} if the tenant is a protected built-in schema ({@code kebab}, {@code default}, {@code public}).
     */
    default boolean isProtectedTenant(String tenantId) {
        if (tenantId == null) {
            return true;
        }
        String clean = TenantRegistrationRules.tenantId(tenantId);
        return "kebab".equals(clean) || "default".equals(clean) || "public".equals(clean);
    }

    /**
     * Returns {@code true} if the tenant schema contains any non-owner staff account (J62:
     * sandbox-only staff accounts count as unpromoted changes so idle sandboxes are archived, not dropped).
     */
    default boolean hasNonOwnerStaff(String tenantId) {
        return false;
    }

    /**
     * Permanently deletes the tenant mapping, platform metadata rows, tenant database schema,
     * and tenant storage folders on disk. Never deletes platform-level VERI*FACTU authorisations,
     * NIF trial records, or owner user accounts.
     */
    void deleteTenantCompletely(String tenantId);

    /**
     * Drops the tenant database schema and removes tenant media/documents on disk, while keeping
     * the {@code public.tenant_locations} row, owner, and link mapping intact so the sandbox can
     * be rebuilt from production or restored from an archive on next open.
     */
    default void dropTenantDataKeepMapping(String tenantId) {
        throw new UnsupportedOperationException("Dropping tenant data while keeping mapping is not supported");
    }

    /**
     * Recreates and migrates the tenant database schema for an existing location mapping.
     */
    default void provisionTenantSchema(String tenantId) {
        throw new UnsupportedOperationException("Provisioning tenant schema is not supported");
    }
}
