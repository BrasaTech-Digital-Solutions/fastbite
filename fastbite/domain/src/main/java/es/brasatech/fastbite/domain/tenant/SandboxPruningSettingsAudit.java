package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;
import java.util.UUID;

public record SandboxPruningSettingsAudit(
        UUID id,
        String changedBy,
        Instant changedAt,
        String changesSummary) {
}
