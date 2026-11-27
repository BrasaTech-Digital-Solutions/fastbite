package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record AdminException(
        UUID id,
        AdminExceptionType type,
        AdminExceptionTargetType targetType,
        String targetId,
        Integer intValue,
        String reason,
        String createdBy,
        Instant createdAt,
        Instant expiresAt,
        String removedBy,
        Instant removedAt) {

    public AdminException {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(targetType, "targetType");
        Objects.requireNonNull(targetId, "targetId");
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(createdBy, "createdBy");
        Objects.requireNonNull(createdAt, "createdAt");
    }

    public boolean isActive(Instant now) {
        if (type.isAuditOnly() || removedAt != null) {
            return false;
        }
        return expiresAt == null || expiresAt.isAfter(now);
    }
}
