package es.brasatech.fastbite.domain.tenant;

import java.time.Instant;

public record SandboxPruningState(
        String tenantId,
        Instant lastLoginAt,
        Instant idleWarnedAt,
        Instant promoteWarn1At,
        Instant promoteWarn2At,
        Instant promoteDeadlineNotifiedAt,
        Instant lastHiddenAt,
        Instant lastUndoneAt,
        SandboxPruningStage lastStage,
        SandboxPruningAction nextAction,
        Instant nextActionAt,
        SandboxPruningAction dryRunWouldAction,
        Instant dryRunWouldAt,
        Instant lastEvaluatedAt) {

    public SandboxPruningState(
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
        this(tenantId, lastLoginAt, idleWarnedAt, promoteWarn1At, promoteWarn2At,
                promoteDeadlineNotifiedAt, null, null, lastStage, nextAction, nextActionAt,
                dryRunWouldAction, dryRunWouldAt, lastEvaluatedAt);
    }
}
