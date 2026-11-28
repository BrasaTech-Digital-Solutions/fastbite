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
        Instant lastEvaluatedAt,
        String lastPromotedBundleHash,
        Instant archivedAt,
        Instant archiveExpiresAt,
        String archivePath,
        Long archiveSizeBytes,
        String archiveSha256,
        Instant droppedAt,
        boolean restoredBannerPending,
        Instant liveNotifiedAt,
        String wakeToken,
        Instant wakeExpiresAt,
        String restoredArchivePath,
        Instant restoredArchiveDeleteAfter) {

    public SandboxPruningState(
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
            Instant lastEvaluatedAt,
            String lastPromotedBundleHash,
            Instant archivedAt,
            Instant archiveExpiresAt,
            String archivePath,
            Long archiveSizeBytes,
            String archiveSha256,
            Instant droppedAt,
            boolean restoredBannerPending,
            Instant liveNotifiedAt) {
        this(tenantId, lastLoginAt, idleWarnedAt, promoteWarn1At, promoteWarn2At,
                promoteDeadlineNotifiedAt, lastHiddenAt, lastUndoneAt, lastStage, nextAction, nextActionAt,
                dryRunWouldAction, dryRunWouldAt, lastEvaluatedAt,
                lastPromotedBundleHash, archivedAt, archiveExpiresAt, archivePath,
                archiveSizeBytes, archiveSha256, droppedAt, restoredBannerPending, liveNotifiedAt,
                null, null, null, null);
    }

    public SandboxPruningState(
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
        this(tenantId, lastLoginAt, idleWarnedAt, promoteWarn1At, promoteWarn2At,
                promoteDeadlineNotifiedAt, lastHiddenAt, lastUndoneAt, lastStage, nextAction, nextActionAt,
                dryRunWouldAction, dryRunWouldAt, lastEvaluatedAt,
                null, null, null, null, null, null, null, false, null, null, null, null, null);
    }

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
                dryRunWouldAction, dryRunWouldAt, lastEvaluatedAt,
                null, null, null, null, null, null, null, false, null, null, null, null, null);
    }

    public boolean isArchived() {
        return archivedAt != null && archivePath != null && !archivePath.isBlank();
    }

    public boolean isSleeping() {
        return droppedAt != null || archivedAt != null;
    }
}
