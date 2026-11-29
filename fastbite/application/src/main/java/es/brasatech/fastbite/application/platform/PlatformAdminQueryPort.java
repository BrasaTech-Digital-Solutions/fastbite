package es.brasatech.fastbite.application.platform;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Read-only platform queries for the unified admin console (owners, location metadata, activity).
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

    List<OwnerSummary> listAllOwners();

    Optional<OwnerSummary> findOwner(String username);

    Map<String, LocationMetadata> locationMetadataByTenant();

    Optional<LocationMetadata> findLocationMetadata(String tenantId);

    /**
     * Returns a map of {@code tenantId -> nif} from {@code public.fiscal_issuers} and {@code public.nif_trials}.
     */
    Map<String, String> nifByTenant();
}
