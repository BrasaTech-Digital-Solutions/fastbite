package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.tenant.SandboxPruningStore;
import es.brasatech.fastbite.domain.tenant.SandboxPruningAction;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettings;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettingsAudit;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
public class SandboxPruningJdbcAdapter implements SandboxPruningStore {

    private final DataSource dataSource;

    public SandboxPruningJdbcAdapter(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public SandboxPruningSettings loadSettings() {
        String sql = "SELECT dry_run, idle_warn_days, idle_hide_days, promote_warn1_days, promote_warn2_days, "
                + "promote_deadline_days, promote_hide_grace_days, undo_grace_days, updated_by, updated_at "
                + "FROM public.sandbox_pruning_settings WHERE id = 1";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return SandboxPruningSettings.DEFAULTS;
            }
            return new SandboxPruningSettings(
                    rs.getBoolean(1),
                    rs.getInt(2),
                    rs.getInt(3),
                    rs.getInt(4),
                    rs.getInt(5),
                    rs.getInt(6),
                    rs.getInt(7),
                    rs.getInt(8),
                    rs.getString(9),
                    toInstant(rs.getTimestamp(10)));
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load sandbox pruning settings", e);
        }
    }

    @Override
    public SandboxPruningSettings saveSettings(
            SandboxPruningSettings settings,
            String changedBy,
            Instant changedAt,
            String changesSummary) {
        String upsert = "UPDATE public.sandbox_pruning_settings SET "
                + "dry_run = ?, idle_warn_days = ?, idle_hide_days = ?, promote_warn1_days = ?, "
                + "promote_warn2_days = ?, promote_deadline_days = ?, promote_hide_grace_days = ?, "
                + "undo_grace_days = ?, updated_by = ?, updated_at = ? WHERE id = 1";
        String insertIfMissing = "INSERT INTO public.sandbox_pruning_settings "
                + "(id, dry_run, idle_warn_days, idle_hide_days, promote_warn1_days, promote_warn2_days, "
                + "promote_deadline_days, promote_hide_grace_days, undo_grace_days, updated_by, updated_at) "
                + "VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        String insertAudit = "INSERT INTO public.sandbox_pruning_settings_audit "
                + "(id, changed_by, changed_at, changes_summary) VALUES (?, ?, ?, ?)";
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                int updated;
                try (PreparedStatement ps = c.prepareStatement(upsert)) {
                    ps.setBoolean(1, settings.dryRun());
                    ps.setInt(2, settings.idleWarnDays());
                    ps.setInt(3, settings.idleHideDays());
                    ps.setInt(4, settings.promoteWarn1Days());
                    ps.setInt(5, settings.promoteWarn2Days());
                    ps.setInt(6, settings.promoteDeadlineDays());
                    ps.setInt(7, settings.promoteHideGraceDays());
                    ps.setInt(8, settings.undoGraceDays());
                    ps.setString(9, changedBy);
                    ps.setTimestamp(10, Timestamp.from(changedAt));
                    updated = ps.executeUpdate();
                }
                if (updated == 0) {
                    try (PreparedStatement ps = c.prepareStatement(insertIfMissing)) {
                        ps.setBoolean(1, settings.dryRun());
                        ps.setInt(2, settings.idleWarnDays());
                        ps.setInt(3, settings.idleHideDays());
                        ps.setInt(4, settings.promoteWarn1Days());
                        ps.setInt(5, settings.promoteWarn2Days());
                        ps.setInt(6, settings.promoteDeadlineDays());
                        ps.setInt(7, settings.promoteHideGraceDays());
                        ps.setInt(8, settings.undoGraceDays());
                        ps.setString(9, changedBy);
                        ps.setTimestamp(10, Timestamp.from(changedAt));
                        ps.executeUpdate();
                    }
                }
                if (changesSummary != null && !changesSummary.isBlank()) {
                    try (PreparedStatement ps = c.prepareStatement(insertAudit)) {
                        ps.setObject(1, UUID.randomUUID());
                        ps.setString(2, changedBy);
                        ps.setTimestamp(3, Timestamp.from(changedAt));
                        ps.setString(4, changesSummary);
                        ps.executeUpdate();
                    }
                }
                c.commit();
                return new SandboxPruningSettings(
                        settings.dryRun(),
                        settings.idleWarnDays(),
                        settings.idleHideDays(),
                        settings.promoteWarn1Days(),
                        settings.promoteWarn2Days(),
                        settings.promoteDeadlineDays(),
                        settings.promoteHideGraceDays(),
                        settings.undoGraceDays(),
                        changedBy,
                        changedAt);
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save sandbox pruning settings", e);
        }
    }

    @Override
    public List<SandboxPruningSettingsAudit> listAudit(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        String sql = "SELECT id, changed_by, changed_at, changes_summary "
                + "FROM public.sandbox_pruning_settings_audit "
                + "ORDER BY changed_at DESC FETCH FIRST " + safeLimit + " ROWS ONLY";
        List<SandboxPruningSettingsAudit> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new SandboxPruningSettingsAudit(
                        toUuid(rs.getObject(1)),
                        rs.getString(2),
                        toInstant(rs.getTimestamp(3)),
                        rs.getString(4)));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list sandbox pruning settings audit", e);
        }
    }

    @Override
    public Optional<SandboxPruningState> findState(String tenantId) {
        String sql = "SELECT tenant_id, last_login_at, idle_warned_at, promote_warn1_at, promote_warn2_at, "
                + "promote_deadline_notified_at, last_hidden_at, last_undone_at, last_stage, next_action, next_action_at, "
                + "dry_run_would_action, dry_run_would_at, last_evaluated_at "
                + "FROM public.sandbox_pruning_state WHERE tenant_id = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapState(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load sandbox pruning state for " + tenantId, e);
        }
    }

    @Override
    public Map<String, SandboxPruningState> findAllStates() {
        String sql = "SELECT tenant_id, last_login_at, idle_warned_at, promote_warn1_at, promote_warn2_at, "
                + "promote_deadline_notified_at, last_hidden_at, last_undone_at, last_stage, next_action, next_action_at, "
                + "dry_run_would_action, dry_run_would_at, last_evaluated_at "
                + "FROM public.sandbox_pruning_state";
        Map<String, SandboxPruningState> map = new HashMap<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                SandboxPruningState state = mapState(rs);
                map.put(state.tenantId(), state);
            }
            return map;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list sandbox pruning states", e);
        }
    }

    @Override
    public Map<String, Instant> findAllLocationCreatedAt() {
        String sql = "SELECT tenant_id, created_at FROM public.tenant_locations";
        Map<String, Instant> map = new HashMap<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Instant created = toInstant(rs.getTimestamp(2));
                if (created != null) {
                    map.put(rs.getString(1), created);
                }
            }
            return map;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to load location creation timestamps", e);
        }
    }

    @Override
    public void recordLogin(String tenantId, Instant loginAt) {
        if (tenantId == null || tenantId.isBlank() || loginAt == null) {
            return;
        }
        String updateSql = "UPDATE public.sandbox_pruning_state "
                + "SET last_login_at = ?, idle_warned_at = NULL "
                + "WHERE tenant_id = ? AND (last_login_at IS NULL OR last_login_at < ?)";
        String existsSql = "SELECT 1 FROM public.sandbox_pruning_state WHERE tenant_id = ?";
        String insertSql = "INSERT INTO public.sandbox_pruning_state (tenant_id, last_login_at) VALUES (?, ?)";
        try (Connection c = dataSource.getConnection()) {
            int updated;
            try (PreparedStatement ps = c.prepareStatement(updateSql)) {
                Timestamp ts = Timestamp.from(loginAt);
                ps.setTimestamp(1, ts);
                ps.setString(2, tenantId);
                ps.setTimestamp(3, ts);
                updated = ps.executeUpdate();
            }
            if (updated > 0) {
                return;
            }
            boolean exists;
            try (PreparedStatement ps = c.prepareStatement(existsSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    exists = rs.next();
                }
            }
            if (!exists) {
                try (PreparedStatement ps = c.prepareStatement(insertSql)) {
                    ps.setString(1, tenantId);
                    ps.setTimestamp(2, Timestamp.from(loginAt));
                    ps.executeUpdate();
                } catch (SQLException race) {
                    try (PreparedStatement ps = c.prepareStatement(updateSql)) {
                        Timestamp ts = Timestamp.from(loginAt);
                        ps.setTimestamp(1, ts);
                        ps.setString(2, tenantId);
                        ps.setTimestamp(3, ts);
                        ps.executeUpdate();
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record sandbox login for " + tenantId, e);
        }
    }

    @Override
    public void recordUndo(String tenantId, Instant undoneAt) {
        if (tenantId == null || tenantId.isBlank() || undoneAt == null) {
            return;
        }
        String updateSql = "UPDATE public.sandbox_pruning_state "
                + "SET last_undone_at = ? "
                + "WHERE tenant_id = ? AND (last_undone_at IS NULL OR last_undone_at < ?)";
        String existsSql = "SELECT 1 FROM public.sandbox_pruning_state WHERE tenant_id = ?";
        String insertSql = "INSERT INTO public.sandbox_pruning_state (tenant_id, last_undone_at) VALUES (?, ?)";
        try (Connection c = dataSource.getConnection()) {
            int updated;
            try (PreparedStatement ps = c.prepareStatement(updateSql)) {
                Timestamp ts = Timestamp.from(undoneAt);
                ps.setTimestamp(1, ts);
                ps.setString(2, tenantId);
                ps.setTimestamp(3, ts);
                updated = ps.executeUpdate();
            }
            if (updated > 0) {
                return;
            }
            boolean exists;
            try (PreparedStatement ps = c.prepareStatement(existsSql)) {
                ps.setString(1, tenantId);
                try (ResultSet rs = ps.executeQuery()) {
                    exists = rs.next();
                }
            }
            if (!exists) {
                try (PreparedStatement ps = c.prepareStatement(insertSql)) {
                    ps.setString(1, tenantId);
                    ps.setTimestamp(2, Timestamp.from(undoneAt));
                    ps.executeUpdate();
                } catch (SQLException race) {
                    try (PreparedStatement ps = c.prepareStatement(updateSql)) {
                        Timestamp ts = Timestamp.from(undoneAt);
                        ps.setTimestamp(1, ts);
                        ps.setString(2, tenantId);
                        ps.setTimestamp(3, ts);
                        ps.executeUpdate();
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record sandbox undo for " + tenantId, e);
        }
    }

    @Override
    public List<String> claimBatch(String claimToken, Instant now, Instant expiresAt, Instant evaluateBefore, int limit) {
        int safeLimit = Math.max(1, limit);
        String ensureRowsSql = "INSERT INTO public.sandbox_pruning_state (tenant_id) "
                + "SELECT l.tenant_id FROM public.tenant_locations l "
                + "WHERE l.tenant_id NOT IN ('default', 'kebab', 'public') "
                + "AND NOT EXISTS (SELECT 1 FROM public.sandbox_pruning_state s WHERE s.tenant_id = l.tenant_id)";
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ps = c.prepareStatement(ensureRowsSql)) {
                    ps.executeUpdate();
                } catch (SQLException ignoredRace) {
                    // Concurrent instance may insert the same missing tenant_id; rollback and continue claiming.
                    c.rollback();
                }

                boolean isPostgres = c.getMetaData().getDatabaseProductName()
                        .toLowerCase(Locale.ROOT).contains("postgres");
                List<String> claimed = new ArrayList<>();
                if (isPostgres) {
                    String pgClaimSql = "UPDATE public.sandbox_pruning_state "
                            + "SET claim_token = ?, claim_expires_at = ? "
                            + "WHERE tenant_id IN ("
                            + "  SELECT tenant_id FROM public.sandbox_pruning_state "
                            + "  WHERE (claim_expires_at IS NULL OR claim_expires_at <= ?) "
                            + "    AND (last_evaluated_at IS NULL OR last_evaluated_at < ?) "
                            + "  ORDER BY last_evaluated_at NULLS FIRST, tenant_id ASC "
                            + "  LIMIT ? FOR UPDATE SKIP LOCKED"
                            + ") RETURNING tenant_id";
                    try (PreparedStatement ps = c.prepareStatement(pgClaimSql)) {
                        ps.setString(1, claimToken);
                        ps.setTimestamp(2, Timestamp.from(expiresAt));
                        ps.setTimestamp(3, Timestamp.from(now));
                        ps.setTimestamp(4, Timestamp.from(evaluateBefore));
                        ps.setInt(5, safeLimit);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                claimed.add(rs.getString(1));
                            }
                        }
                    }
                } else {
                    String selectSql = "SELECT tenant_id FROM public.sandbox_pruning_state "
                            + "WHERE (claim_expires_at IS NULL OR claim_expires_at <= ?) "
                            + "  AND (last_evaluated_at IS NULL OR last_evaluated_at < ?) "
                            + "ORDER BY last_evaluated_at NULLS FIRST, tenant_id ASC "
                            + "FETCH FIRST " + safeLimit + " ROWS ONLY FOR UPDATE SKIP LOCKED";
                    try (PreparedStatement ps = c.prepareStatement(selectSql)) {
                        ps.setTimestamp(1, Timestamp.from(now));
                        ps.setTimestamp(2, Timestamp.from(evaluateBefore));
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                claimed.add(rs.getString(1));
                            }
                        }
                    }
                    if (!claimed.isEmpty()) {
                        String updateSql = "UPDATE public.sandbox_pruning_state "
                                + "SET claim_token = ?, claim_expires_at = ? WHERE tenant_id = ?";
                        try (PreparedStatement ps = c.prepareStatement(updateSql)) {
                            Timestamp exp = Timestamp.from(expiresAt);
                            for (String tenantId : claimed) {
                                ps.setString(1, claimToken);
                                ps.setTimestamp(2, exp);
                                ps.setString(3, tenantId);
                                ps.addBatch();
                            }
                            ps.executeBatch();
                        }
                    }
                }
                c.commit();
                return claimed;
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to claim sandbox pruning batch", e);
        }
    }

    @Override
    public void saveEvaluation(EvaluationUpdate update, String claimToken) {
        // Never overwrite last_login_at or last_undone_at; only set warning/hide timestamps when newly produced,
        // and only set idle_warned_at if no newer login arrived after the warning timestamp. Always clear claim.
        String sql = "UPDATE public.sandbox_pruning_state SET "
                + "idle_warned_at = CASE WHEN ? IS NOT NULL AND (last_login_at IS NULL OR last_login_at <= ?) THEN ? ELSE idle_warned_at END, "
                + "promote_warn1_at = COALESCE(?, promote_warn1_at), "
                + "promote_warn2_at = COALESCE(?, promote_warn2_at), "
                + "promote_deadline_notified_at = COALESCE(?, promote_deadline_notified_at), "
                + "last_hidden_at = COALESCE(?, last_hidden_at), "
                + "last_stage = ?, next_action = ?, next_action_at = ?, "
                + "dry_run_would_action = ?, dry_run_would_at = ?, last_evaluated_at = ?, "
                + "claim_token = NULL, claim_expires_at = NULL "
                + "WHERE tenant_id = ? AND claim_token = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            setTimestamp(ps, 1, update.newIdleWarnedAt());
            setTimestamp(ps, 2, update.newIdleWarnedAt());
            setTimestamp(ps, 3, update.newIdleWarnedAt());
            setTimestamp(ps, 4, update.newPromoteWarn1At());
            setTimestamp(ps, 5, update.newPromoteWarn2At());
            setTimestamp(ps, 6, update.newPromoteDeadlineNotifiedAt());
            setTimestamp(ps, 7, update.newHiddenAt());
            ps.setString(8, update.lastStage() == null ? null : update.lastStage().name());
            ps.setString(9, update.nextAction() == null ? null : update.nextAction().name());
            setTimestamp(ps, 10, update.nextActionAt());
            ps.setString(11, update.dryRunWouldAction() == null ? null : update.dryRunWouldAction().name());
            setTimestamp(ps, 12, update.dryRunWouldAt());
            setTimestamp(ps, 13, update.lastEvaluatedAt());
            ps.setString(14, update.tenantId());
            ps.setString(15, claimToken);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save sandbox pruning evaluation for " + update.tenantId(), e);
        }
    }

    @Override
    public void releaseClaim(String tenantId, String claimToken) {
        String sql = "UPDATE public.sandbox_pruning_state SET claim_token = NULL, claim_expires_at = NULL "
                + "WHERE tenant_id = ? AND claim_token = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, claimToken);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to release sandbox pruning claim for " + tenantId, e);
        }
    }

    private static SandboxPruningState mapState(ResultSet rs) throws SQLException {
        return new SandboxPruningState(
                rs.getString(1),
                toInstant(rs.getTimestamp(2)),
                toInstant(rs.getTimestamp(3)),
                toInstant(rs.getTimestamp(4)),
                toInstant(rs.getTimestamp(5)),
                toInstant(rs.getTimestamp(6)),
                toInstant(rs.getTimestamp(7)),
                toInstant(rs.getTimestamp(8)),
                parseStage(rs.getString(9)),
                parseAction(rs.getString(10)),
                toInstant(rs.getTimestamp(11)),
                parseAction(rs.getString(12)),
                toInstant(rs.getTimestamp(13)),
                toInstant(rs.getTimestamp(14)));
    }

    private static SandboxPruningStage parseStage(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return SandboxPruningStage.valueOf(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static SandboxPruningAction parseAction(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return SandboxPruningAction.valueOf(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static void setTimestamp(PreparedStatement ps, int idx, Instant instant) throws SQLException {
        if (instant == null) {
            ps.setNull(idx, Types.TIMESTAMP_WITH_TIMEZONE);
        } else {
            ps.setTimestamp(idx, Timestamp.from(instant));
        }
    }

    private static UUID toUuid(Object value) {
        if (value instanceof UUID u) {
            return u;
        }
        return UUID.fromString(String.valueOf(value));
    }
}
