package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.domain.tenant.SandboxPruningSettings;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettingsAudit;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Persistence port for sandbox pruning settings, settings audit trail, and per-location pruning state.
 */
public interface SandboxPruningStore {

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

    boolean tryClaim(String tenantId, String claimToken, Instant now, Instant expiresAt);

    void saveEvaluation(SandboxPruningState state, String claimToken);

    void releaseClaim(String tenantId, String claimToken);
}
