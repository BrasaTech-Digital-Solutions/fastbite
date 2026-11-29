package es.brasatech.fastbite.application.platform;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Read-only platform queries for the unified admin console (aggregate home counts, bounded paged
 * directory search, and single-row location/owner lookups).
 */
public interface PlatformAdminQueryPort {

    record OwnerSummary(
            String username,
            String fullName,
            String email,
            boolean emailVerified,
            boolean active,
            Instant lastActivityAt) {
    }

    record LocationMetadata(
            String tenantId,
            Instant createdAt,
            Instant lastActivityAt) {
    }

    record DirectoryLocationItem(
            String tenantId,
            String ownerUsername,
            String ownerEmail,
            String customDomain,
            String nif,
            String billingStatus,
            Instant trialStartedAt,
            Instant closedAt,
            Instant pendingDeleteAt,
            String pruningStage,
            Instant createdAt,
            Instant lastActivityAt) {
    }

    record DirectoryOwnerItem(
            String username,
            String fullName,
            String email,
            boolean emailVerified,
            boolean active,
            int locationCount,
            Instant lastActivityAt,
            Instant pendingEraseAfter) {
    }

    record PagedResult<T>(
            List<T> items,
            int totalCount) {
    }

    record HomeCounts(
            long ownerCount,
            long totalLocations,
            long trialCount,
            long paidCount,
            long hiddenCount,
            long closedOrArchivedCount,
            long sandboxActiveCount,
            long trialsEndingSoon,
            long verifactuHolds,
            long pruningWouldDo) {
        public static final HomeCounts EMPTY = new HomeCounts(0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    List<OwnerSummary> listAllOwners();

    Optional<OwnerSummary> findOwner(String username);

    Map<String, LocationMetadata> locationMetadataByTenant();

    Optional<LocationMetadata> findLocationMetadata(String tenantId);

    Map<String, String> nifByTenant();

    default PagedResult<DirectoryLocationItem> searchLocations(String query, int page, int pageSize) {
        return new PagedResult<>(List.of(), 0);
    }

    default PagedResult<DirectoryOwnerItem> searchOwners(String query, int page, int pageSize) {
        return new PagedResult<>(List.of(), 0);
    }

    default HomeCounts homeCounts(boolean production, boolean collaborationActive, Instant now) {
        return HomeCounts.EMPTY;
    }
}
