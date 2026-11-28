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

    default void recordPromotedBundleHash(String tenantId, String bundleHash) {
    }

    default void markLiveDropped(
            String tenantId,
            Instant droppedAt,
            Instant liveNotifiedAt,
            Instant evaluatedAt,
            String claimToken) {
    }

    default void markLiveArchived(
            String tenantId,
            Instant archivedAt,
            Instant archiveExpiresAt,
            String archivePath,
            long archiveSizeBytes,
            String archiveSha256,
            Instant droppedAt,
            Instant liveNotifiedAt,
            Instant evaluatedAt,
            String claimToken) {
    }

    default void markArchiveExpired(
            String tenantId,
            Instant droppedAt,
            Instant evaluatedAt,
            String claimToken) {
    }

    default void markAwakeFromRebuild(String tenantId, String promotedBundleHash, Instant now) {
    }

    default void markAwakeFromArchive(String tenantId, Instant now) {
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
