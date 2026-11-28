package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;

public record SandboxPruningState(
        String tenantId,
        Instant lastLoginAt,
        Instant idleWarnedAt,
        Instant promoteWarn1At,
        Instant promoteWarn2At,
        Instant promoteDeadlineNotifiedAt,
        SandboxPruningStage lastStage,
        SandboxPruningAction nextAction,
        Instant nextActionAt,
        SandboxPruningAction dryRunWouldAction,
        Instant dryRunWouldAt,
        Instant lastEvaluatedAt) {
}
