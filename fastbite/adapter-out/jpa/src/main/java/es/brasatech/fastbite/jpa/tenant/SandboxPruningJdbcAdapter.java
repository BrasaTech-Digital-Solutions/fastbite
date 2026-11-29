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
                + "promote_deadline_days, promote_hide_grace_days, undo_grace_days, live_idle_days, archive_retention_months, "
                + "updated_by, updated_at "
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
                    rs.getInt(9),
                    rs.getInt(10),
                    rs.getString(11),
                    toInstant(rs.getTimestamp(12)));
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
                + "undo_grace_days = ?, live_idle_days = ?, archive_retention_months = ?, updated_by = ?, updated_at = ? WHERE id = 1";
        String insertIfMissing = "INSERT INTO public.sandbox_pruning_settings "
                + "(id, dry_run, idle_warn_days, idle_hide_days, promote_warn1_days, promote_warn2_days, "
                + "promote_deadline_days, promote_hide_grace_days, undo_grace_days, live_idle_days, archive_retention_months, updated_by, updated_at) "
                + "VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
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
                    ps.setInt(9, settings.liveIdleDays());
                    ps.setInt(10, settings.archiveRetentionMonths());
                    ps.setString(11, changedBy);
                    ps.setTimestamp(12, Timestamp.from(changedAt));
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
                        ps.setInt(9, settings.liveIdleDays());
                        ps.setInt(10, settings.archiveRetentionMonths());
                        ps.setString(11, changedBy);
                        ps.setTimestamp(12, Timestamp.from(changedAt));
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
                        settings.liveIdleDays(),
                        settings.archiveRetentionMonths(),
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

    private static final String STATE_COLUMNS =
            "tenant_id, last_login_at, idle_warned_at, promote_warn1_at, promote_warn2_at, "
            + "promote_deadline_notified_at, last_hidden_at, last_undone_at, last_stage, next_action, next_action_at, "
            + "dry_run_would_action, dry_run_would_at, last_evaluated_at, "
            + "last_promoted_bundle_hash, archived_at, archive_expires_at, archive_path, archive_size_bytes, "
            + "archive_sha256, dropped_at, restored_banner_pending, live_notified_at, "
            + "wake_token, wake_expires_at, restored_archive_path, restored_archive_delete_after";

    @Override
    public Optional<SandboxPruningState> findState(String tenantId) {
        String sql = "SELECT " + STATE_COLUMNS + " FROM public.sandbox_pruning_state WHERE tenant_id = ?";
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
        String sql = "SELECT " + STATE_COLUMNS + " FROM public.sandbox_pruning_state";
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
    public void deleteState(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return;
        }
        String sql = "DELETE FROM public.sandbox_pruning_state WHERE tenant_id = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId.strip());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete sandbox pruning state for " + tenantId, e);
        }
    }

    @Override
    public void recordPromotedBundleHash(String tenantId, String bundleHash) {
        if (tenantId == null || tenantId.isBlank() || bundleHash == null || bundleHash.isBlank()) {
            return;
        }
        String cleanTenant = tenantId.strip();
        String cleanHash = bundleHash.strip();
        String updateSql = "UPDATE public.sandbox_pruning_state SET last_promoted_bundle_hash = ? WHERE tenant_id = ?";
        String insertSql = "INSERT INTO public.sandbox_pruning_state (tenant_id, last_promoted_bundle_hash) VALUES (?, ?)";
        try (Connection c = dataSource.getConnection()) {
            int updated;
            try (PreparedStatement ps = c.prepareStatement(updateSql)) {
                ps.setString(1, cleanHash);
                ps.setString(2, cleanTenant);
                updated = ps.executeUpdate();
            }
            if (updated == 0) {
                try (PreparedStatement ps = c.prepareStatement(insertSql)) {
                    ps.setString(1, cleanTenant);
                    ps.setString(2, cleanHash);
                    ps.executeUpdate();
                } catch (SQLException race) {
                    try (PreparedStatement ps = c.prepareStatement(updateSql)) {
                        ps.setString(1, cleanHash);
                        ps.setString(2, cleanTenant);
                        ps.executeUpdate();
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record promoted bundle hash for " + cleanTenant, e);
        }
    }

    @Override
    public void clearPromotedBundleHash(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return;
        }
        String sql = "UPDATE public.sandbox_pruning_state SET last_promoted_bundle_hash = NULL WHERE tenant_id = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId.strip());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to clear promoted bundle hash for " + tenantId, e);
        }
    }

    @Override
    public boolean markLiveDropped(
            String tenantId,
            Instant expectedLastLoginAt,
            Instant droppedAt,
            Instant liveNotifiedAt,
            Instant evaluatedAt,
            String claimToken) {
        StringBuilder sql = new StringBuilder(
                "UPDATE public.sandbox_pruning_state SET dropped_at = ?, "
                + "archived_at = NULL, archive_expires_at = NULL, archive_path = NULL, archive_size_bytes = NULL, archive_sha256 = NULL, ");
        if (liveNotifiedAt != null) {
            sql.append("live_notified_at = ?, ");
        }
        sql.append("last_stage = ?, next_action = ?, next_action_at = NULL, "
                + "dry_run_would_action = NULL, dry_run_would_at = NULL, last_evaluated_at = ? "
                + "WHERE tenant_id = ? AND claim_token = ? AND claim_expires_at > ? AND ");
        sql.append(expectedLastLoginAt == null ? "last_login_at IS NULL" : "last_login_at = ?");
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql.toString())) {
            int idx = 1;
            setTimestamp(ps, idx++, droppedAt);
            if (liveNotifiedAt != null) {
                setTimestamp(ps, idx++, liveNotifiedAt);
            }
            ps.setString(idx++, SandboxPruningStage.LIVE_IDLE_DROP.name());
            ps.setString(idx++, SandboxPruningAction.NONE.name());
            setTimestamp(ps, idx++, evaluatedAt);
            ps.setString(idx++, tenantId);
            ps.setString(idx++, claimToken);
            setTimestamp(ps, idx++, evaluatedAt);
            if (expectedLastLoginAt != null) {
                setTimestamp(ps, idx, expectedLastLoginAt);
            }
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark live sandbox dropped for " + tenantId, e);
        }
    }

    @Override
    public boolean markLiveArchived(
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
        StringBuilder sql = new StringBuilder(
                "UPDATE public.sandbox_pruning_state SET archived_at = ?, archive_expires_at = ?, "
                + "archive_path = ?, archive_size_bytes = ?, archive_sha256 = ?, dropped_at = ?, ");
        if (liveNotifiedAt != null) {
            sql.append("live_notified_at = ?, ");
        }
        sql.append("last_stage = ?, next_action = ?, next_action_at = ?, "
                + "dry_run_would_action = NULL, dry_run_would_at = NULL, last_evaluated_at = ? "
                + "WHERE tenant_id = ? AND claim_token = ? AND claim_expires_at > ? AND ");
        sql.append(expectedLastLoginAt == null ? "last_login_at IS NULL" : "last_login_at = ?");
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql.toString())) {
            int idx = 1;
            setTimestamp(ps, idx++, archivedAt);
            setTimestamp(ps, idx++, archiveExpiresAt);
            ps.setString(idx++, archivePath);
            ps.setLong(idx++, archiveSizeBytes);
            ps.setString(idx++, archiveSha256);
            setTimestamp(ps, idx++, droppedAt);
            if (liveNotifiedAt != null) {
                setTimestamp(ps, idx++, liveNotifiedAt);
            }
            ps.setString(idx++, SandboxPruningStage.ARCHIVED.name());
            ps.setString(idx++, SandboxPruningAction.EXPIRE_ARCHIVE.name());
            setTimestamp(ps, idx++, archiveExpiresAt);
            setTimestamp(ps, idx++, evaluatedAt);
            ps.setString(idx++, tenantId);
            ps.setString(idx++, claimToken);
            setTimestamp(ps, idx++, evaluatedAt);
            if (expectedLastLoginAt != null) {
                setTimestamp(ps, idx, expectedLastLoginAt);
            }
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark live sandbox archived for " + tenantId, e);
        }
    }

    @Override
    public boolean markArchiveExpired(String tenantId, Instant droppedAt, Instant evaluatedAt, String claimToken) {
        String sql = "UPDATE public.sandbox_pruning_state SET "
                + "archived_at = NULL, archive_expires_at = NULL, archive_path = NULL, "
                + "archive_size_bytes = NULL, archive_sha256 = NULL, dropped_at = ?, "
                + "last_stage = ?, next_action = ?, next_action_at = NULL, "
                + "dry_run_would_action = NULL, dry_run_would_at = NULL, last_evaluated_at = ? "
                + "WHERE tenant_id = ? AND claim_token = ? AND claim_expires_at > ? AND (wake_expires_at IS NULL OR wake_expires_at <= ?)";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            setTimestamp(ps, 1, droppedAt);
            ps.setString(2, SandboxPruningStage.LIVE_IDLE_DROP.name());
            ps.setString(3, SandboxPruningAction.NONE.name());
            setTimestamp(ps, 4, evaluatedAt);
            ps.setString(5, tenantId);
            ps.setString(6, claimToken);
            setTimestamp(ps, 7, evaluatedAt);
            setTimestamp(ps, 8, evaluatedAt);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark sandbox archive expired for " + tenantId, e);
        }
    }

    @Override
    public boolean claimWake(String tenantId, String wakeToken, Instant now, Instant expiresAt) {
        String sql = "UPDATE public.sandbox_pruning_state SET wake_token = ?, wake_expires_at = ? "
                + "WHERE tenant_id = ? AND (dropped_at IS NOT NULL OR archived_at IS NOT NULL) "
                + "AND (claim_token IS NULL OR claim_expires_at <= ?) "
                + "AND (wake_expires_at IS NULL OR wake_expires_at <= ?)";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, wakeToken);
            setTimestamp(ps, 2, expiresAt);
            ps.setString(3, tenantId);
            setTimestamp(ps, 4, now);
            setTimestamp(ps, 5, now);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to claim sandbox wake lock for " + tenantId, e);
        }
    }

    @Override
    public boolean claimSyncWake(String tenantId, String wakeToken, Instant now, Instant expiresAt) {
        String sql = "UPDATE public.sandbox_pruning_state SET wake_token = ?, wake_expires_at = ? "
                + "WHERE tenant_id = ? AND dropped_at IS NULL AND archived_at IS NULL "
                + "AND (claim_token IS NULL OR claim_expires_at <= ?) "
                + "AND (wake_expires_at IS NULL OR wake_expires_at <= ?)";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, wakeToken);
            setTimestamp(ps, 2, expiresAt);
            ps.setString(3, tenantId);
            setTimestamp(ps, 4, now);
            setTimestamp(ps, 5, now);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to claim sandbox sync lock for " + tenantId, e);
        }
    }

    @Override
    public boolean renewWake(String tenantId, String wakeToken, Instant newExpiresAt) {
        String sql = "UPDATE public.sandbox_pruning_state SET wake_expires_at = ? "
                + "WHERE tenant_id = ? AND wake_token = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            setTimestamp(ps, 1, newExpiresAt);
            ps.setString(2, tenantId);
            ps.setString(3, wakeToken);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to renew sandbox wake lock for " + tenantId, e);
        }
    }

    @Override
    public void releaseWake(String tenantId, String wakeToken) {
        String sql = "UPDATE public.sandbox_pruning_state SET wake_token = NULL, wake_expires_at = NULL "
                + "WHERE tenant_id = ? AND wake_token = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, wakeToken);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to release sandbox wake lock for " + tenantId, e);
        }
    }

    @Override
    public boolean markAwakeFromRebuild(String tenantId, String wakeToken, String promotedBundleHash, Instant now) {
        String sql = "UPDATE public.sandbox_pruning_state SET "
                + "dropped_at = NULL, archived_at = NULL, archive_expires_at = NULL, archive_path = NULL, "
                + "archive_size_bytes = NULL, archive_sha256 = NULL, live_notified_at = NULL, "
                + "wake_token = NULL, wake_expires_at = NULL, "
                + "restored_banner_pending = FALSE, last_promoted_bundle_hash = ?, "
                + "last_stage = ?, next_action = ?, next_action_at = NULL, "
                + "dry_run_would_action = NULL, dry_run_would_at = NULL "
                + "WHERE tenant_id = ? AND wake_token = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            if (promotedBundleHash == null || promotedBundleHash.isBlank()) {
                ps.setNull(1, Types.VARCHAR);
            } else {
                ps.setString(1, promotedBundleHash);
            }
            ps.setString(2, SandboxPruningStage.PROMOTED.name());
            ps.setString(3, SandboxPruningAction.NONE.name());
            ps.setString(4, tenantId);
            ps.setString(5, wakeToken);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark sandbox awake after rebuild for " + tenantId, e);
        }
    }

    @Override
    public boolean markAwakeFromArchive(
            String tenantId,
            String wakeToken,
            String restoredArchivePath,
            Instant deleteAfter,
            Instant now) {
        String sql = "UPDATE public.sandbox_pruning_state SET "
                + "dropped_at = NULL, archived_at = NULL, archive_expires_at = NULL, archive_path = NULL, "
                + "archive_size_bytes = NULL, archive_sha256 = NULL, live_notified_at = NULL, "
                + "wake_token = NULL, wake_expires_at = NULL, "
                + "restored_archive_path = ?, restored_archive_delete_after = ?, "
                + "restored_banner_pending = TRUE, "
                + "last_stage = ?, next_action = ?, next_action_at = NULL, "
                + "dry_run_would_action = NULL, dry_run_would_at = NULL "
                + "WHERE tenant_id = ? AND wake_token = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, restoredArchivePath);
            setTimestamp(ps, 2, deleteAfter);
            ps.setString(3, SandboxPruningStage.PROMOTED.name());
            ps.setString(4, SandboxPruningAction.NONE.name());
            ps.setString(5, tenantId);
            ps.setString(6, wakeToken);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark sandbox awake after archive restore for " + tenantId, e);
        }
    }

    @Override
    public List<RestoredArchiveCleanup> findExpiredRestoredArchives(Instant now, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        String sql = "SELECT tenant_id, restored_archive_path FROM public.sandbox_pruning_state "
                + "WHERE restored_archive_path IS NOT NULL AND restored_archive_delete_after IS NOT NULL "
                + "AND restored_archive_delete_after <= ? "
                + "ORDER BY restored_archive_delete_after ASC FETCH FIRST " + safeLimit + " ROWS ONLY";
        List<RestoredArchiveCleanup> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            setTimestamp(ps, 1, now);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new RestoredArchiveCleanup(rs.getString(1), rs.getString(2)));
                }
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list expired restored sandbox archives", e);
        }
    }

    @Override
    public void clearRestoredArchive(String tenantId, String expectedArchivePath) {
        String sql = "UPDATE public.sandbox_pruning_state "
                + "SET restored_archive_path = NULL, restored_archive_delete_after = NULL "
                + "WHERE tenant_id = ? AND restored_archive_path = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, expectedArchivePath);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to clear restored archive metadata for " + tenantId, e);
        }
    }

    @Override
    public boolean consumeRestoredBanner(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return false;
        }
        String sql = "UPDATE public.sandbox_pruning_state SET restored_banner_pending = FALSE "
                + "WHERE tenant_id = ? AND restored_banner_pending = TRUE";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, tenantId.strip());
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to consume restored banner flag for " + tenantId, e);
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
                            + "  SELECT s.tenant_id FROM public.sandbox_pruning_state s "
                            + "  WHERE s.tenant_id NOT IN ('default', 'kebab', 'public') "
                            + "    AND EXISTS (SELECT 1 FROM public.tenant_locations l WHERE l.tenant_id = s.tenant_id) "
                            + "    AND (s.claim_expires_at IS NULL OR s.claim_expires_at <= ?) "
                            + "    AND (s.wake_expires_at IS NULL OR s.wake_expires_at <= ?) "
                            + "    AND (s.last_evaluated_at IS NULL OR s.last_evaluated_at < ?) "
                            + "  ORDER BY s.last_evaluated_at NULLS FIRST, s.tenant_id ASC "
                            + "  LIMIT ? FOR UPDATE SKIP LOCKED"
                            + ") RETURNING tenant_id";
                    try (PreparedStatement ps = c.prepareStatement(pgClaimSql)) {
                        ps.setString(1, claimToken);
                        ps.setTimestamp(2, Timestamp.from(expiresAt));
                        ps.setTimestamp(3, Timestamp.from(now));
                        ps.setTimestamp(4, Timestamp.from(now));
                        ps.setTimestamp(5, Timestamp.from(evaluateBefore));
                        ps.setInt(6, safeLimit);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                claimed.add(rs.getString(1));
                            }
                        }
                    }
                } else {
                    String selectSql = "SELECT s.tenant_id FROM public.sandbox_pruning_state s "
                            + "WHERE s.tenant_id NOT IN ('default', 'kebab', 'public') "
                            + "  AND EXISTS (SELECT 1 FROM public.tenant_locations l WHERE l.tenant_id = s.tenant_id) "
                            + "  AND (s.claim_expires_at IS NULL OR s.claim_expires_at <= ?) "
                            + "  AND (s.wake_expires_at IS NULL OR s.wake_expires_at <= ?) "
                            + "  AND (s.last_evaluated_at IS NULL OR s.last_evaluated_at < ?) "
                            + "ORDER BY s.last_evaluated_at NULLS FIRST, s.tenant_id ASC "
                            + "FETCH FIRST " + safeLimit + " ROWS ONLY FOR UPDATE SKIP LOCKED";
                    try (PreparedStatement ps = c.prepareStatement(selectSql)) {
                        ps.setTimestamp(1, Timestamp.from(now));
                        ps.setTimestamp(2, Timestamp.from(now));
                        ps.setTimestamp(3, Timestamp.from(evaluateBefore));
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
        // Build SET clauses dynamically so we never bind an untyped null inside CASE/COALESCE on PostgreSQL,
        // never overwrite last_login_at or last_undone_at, and always clear the claim lease.
        StringBuilder sql = new StringBuilder("UPDATE public.sandbox_pruning_state SET ");
        List<Object> params = new ArrayList<>();
        if (update.newIdleWarnedAt() != null) {
            sql.append("idle_warned_at = CASE WHEN last_login_at IS NULL OR last_login_at <= ? THEN ? ELSE idle_warned_at END, ");
            params.add(update.newIdleWarnedAt());
            params.add(update.newIdleWarnedAt());
        }
        if (update.newPromoteWarn1At() != null) {
            sql.append("promote_warn1_at = ?, ");
            params.add(update.newPromoteWarn1At());
        }
        if (update.newPromoteWarn2At() != null) {
            sql.append("promote_warn2_at = ?, ");
            params.add(update.newPromoteWarn2At());
        }
        if (update.newPromoteDeadlineNotifiedAt() != null) {
            sql.append("promote_deadline_notified_at = ?, ");
            params.add(update.newPromoteDeadlineNotifiedAt());
        }
        if (update.newHiddenAt() != null) {
            sql.append("last_hidden_at = ?, ");
            params.add(update.newHiddenAt());
        }
        sql.append("last_stage = ?, next_action = ?, next_action_at = ?, ");
        sql.append("dry_run_would_action = ?, dry_run_would_at = ?, last_evaluated_at = ?, ");
        sql.append("claim_token = NULL, claim_expires_at = NULL ");
        sql.append("WHERE tenant_id = ? AND claim_token = ?");

        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql.toString())) {
            int idx = 1;
            for (Object param : params) {
                setTimestamp(ps, idx++, (Instant) param);
            }
            ps.setString(idx++, update.lastStage() == null ? null : update.lastStage().name());
            ps.setString(idx++, update.nextAction() == null ? null : update.nextAction().name());
            setTimestamp(ps, idx++, update.nextActionAt());
            ps.setString(idx++, update.dryRunWouldAction() == null ? null : update.dryRunWouldAction().name());
            setTimestamp(ps, idx++, update.dryRunWouldAt());
            setTimestamp(ps, idx++, update.lastEvaluatedAt());
            ps.setString(idx++, update.tenantId());
            ps.setString(idx, claimToken);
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
        long sizeVal = rs.getLong(19);
        Long archiveSize = rs.wasNull() ? null : sizeVal;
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
                toInstant(rs.getTimestamp(14)),
                rs.getString(15),
                toInstant(rs.getTimestamp(16)),
                toInstant(rs.getTimestamp(17)),
                rs.getString(18),
                archiveSize,
                rs.getString(20),
                toInstant(rs.getTimestamp(21)),
                rs.getBoolean(22),
                toInstant(rs.getTimestamp(23)),
                rs.getString(24),
                toInstant(rs.getTimestamp(25)),
                rs.getString(26),
                toInstant(rs.getTimestamp(27)));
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
