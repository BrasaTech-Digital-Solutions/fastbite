package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for platform-admin exceptions and audit entries.
 * Removing an exception sets {@code removedBy} and {@code removedAt}, preserving full history.
 */
public interface AdminExceptionStore {

    AdminException save(AdminException exception);

    Optional<AdminException> findById(UUID id);

    boolean markRemoved(UUID id, String removedBy, Instant removedAt);

    List<AdminException> findAll();

    List<AdminException> findActive(Instant now);

    List<AdminException> findActiveForTarget(AdminExceptionTargetType targetType, String targetId, Instant now);

    List<AdminException> findActiveByType(AdminExceptionType type, Instant now);
}
