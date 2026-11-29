package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.domain.tenant.SandboxPruningAction;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettings;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettingsAudit;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Persistence port for sandbox pruning settings, settings audit trail, and per-location pruning state.
 */
public interface SandboxPruningStore {

    /**
     * Patch written by {@link #saveEvaluation(EvaluationUpdate, String)}. Only non-null timestamp
     * fields are written so concurrent logins or undos are never overwritten with stale values.
     */
    record EvaluationUpdate(
            String tenantId,
            Instant newIdleWarnedAt,
            Instant newPromoteWarn1At,
            Instant newPromoteWarn2At,
            Instant newPromoteDeadlineNotifiedAt,
            Instant newHiddenAt,
            SandboxPruningStage lastStage,
            SandboxPruningAction nextAction,
            Instant nextActionAt,
            SandboxPruningAction dryRunWouldAction,
            Instant dryRunWouldAt,
            Instant lastEvaluatedAt) {
    }

    SandboxPruningSettings loadSettings();

    SandboxPruningSettings saveSettings(
            SandboxPruningSettings settings,
            String changedBy,
            Instant changedAt,
            String changesSummary);

    List<SandboxPruningSettingsAudit> listAudit(int limit);

    Optional<SandboxPruningState> findState(String tenantId);

    Map<String, SandboxPruningState> findAllStates();

    Map<String, Instant> findAllLocationCreatedAt();

    void recordLogin(String tenantId, Instant loginAt);

    void recordUndo(String tenantId, Instant undoneAt);

    void deleteState(String tenantId);

    record RestoredArchiveCleanup(String tenantId, String archivePath) {
    }

    default void recordPromotedBundleHash(String tenantId, String bundleHash) {
    }

    default void clearPromotedBundleHash(String tenantId) {
    }

    /**
     * Atomically records a live-idle drop ONLY IF {@code claim_token} still matches AND
     * {@code last_login_at} has not changed since {@code expectedLastLoginAt}. Returns {@code true}
     * only when exactly 1 row was updated; callers MUST NOT drop the schema unless this returns {@code true}.
     */
    default boolean markLiveDropped(
            String tenantId,
            Instant expectedLastLoginAt,
            Instant droppedAt,
            Instant liveNotifiedAt,
            Instant evaluatedAt,
            String claimToken) {
        return false;
    }

    /**
     * Atomically records a verified archive + drop ONLY IF {@code claim_token} still matches AND
     * {@code last_login_at} has not changed since {@code expectedLastLoginAt}. Returns {@code true}
     * only when exactly 1 row was updated; callers MUST delete the new zip and abort if this returns {@code false}.
     */
    default boolean markLiveArchived(
            String tenantId,
            Instant expectedLastLoginAt,
            Instant archivedAt,
            Instant archiveExpiresAt,
            String archivePath,
            long archiveSizeBytes,
            String archiveSha256,
            Instant droppedAt,
            Instant liveNotifiedAt,
            Instant evaluatedAt,
            String claimToken) {
        return false;
    }

    default boolean markArchiveExpired(
            String tenantId,
            Instant droppedAt,
            Instant evaluatedAt,
            String claimToken) {
        return false;
    }

    /**
     * Multi-instance DB wake lock: claims a sleeping location for wake-up only when no active
     * pruning claim or wake lease holds the row. Returns {@code true} only if this caller won the lock.
     */
    default boolean claimWake(String tenantId, String wakeToken, Instant now, Instant expiresAt) {
        return false;
    }

    /**
     * Multi-instance DB lease for an awake clean-sandbox sync from production: claims {@code wake_token}
     * only when the location is awake and no active pruning claim or wake lease holds the row.
     */
    default boolean claimSyncWake(String tenantId, String wakeToken, Instant now, Instant expiresAt) {
        return false;
    }

    /** Renews an active wake lease conditionally on {@code wakeToken}; returns {@code false} if lost. */
    default boolean renewWake(String tenantId, String wakeToken, Instant newExpiresAt) {
        return false;
    }

    default void releaseWake(String tenantId, String wakeToken) {
    }

    default boolean markAwakeFromRebuild(String tenantId, String wakeToken, String promotedBundleHash, Instant now) {
        return false;
    }

    default boolean markAwakeFromArchive(
            String tenantId,
            String wakeToken,
            String restoredArchivePath,
            Instant deleteAfter,
            Instant now) {
        return false;
    }

    default List<RestoredArchiveCleanup> findExpiredRestoredArchives(Instant now, int limit) {
        return List.of();
    }

    default void clearRestoredArchive(String tenantId, String expectedArchivePath) {
    }

    default boolean consumeRestoredBanner(String tenantId) {
        return false;
    }

    /**
     * Atomically claims up to {@code limit} eligible sandbox locations whose claim has expired
     * and whose {@code last_evaluated_at} is null or older than {@code evaluateBefore},
     * ordered oldest-evaluated first so large fleets never starve.
     */
    List<String> claimBatch(String claimToken, Instant now, Instant expiresAt, Instant evaluateBefore, int limit);

    /**
     * Persists only the changed evaluation fields without overwriting a newer {@code last_login_at}
     * or {@code last_undone_at}, and clears the claim lease.
     */
    void saveEvaluation(EvaluationUpdate update, String claimToken);

    void releaseClaim(String tenantId, String claimToken);

    default void releaseClaims(List<String> tenantIds, String claimToken) {
        if (tenantIds == null) {
            return;
        }
        for (String tenantId : tenantIds) {
            releaseClaim(tenantId, claimToken);
        }
    }
}
