package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.SandboxProvisioningPort;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.statement;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.transaction;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.update;

/** Production's list of locations to set up in the sandbox, in the platform schema. */
@Component
public class SandboxProvisioningJdbcAdapter implements SandboxProvisioningPort {

    private static final String SELECT = "SELECT p.tenant_id, p.owner_username, u.full_name, p.plan, p.state, p.attempts, "
            + "p.last_error, p.next_attempt_at, u.email, u.email_verified_at, u.account_language FROM public.sandbox_provisioning p "
            + "LEFT JOIN public.users u ON u.username = p.owner_username ";

    private final DataSource dataSource;

    public SandboxProvisioningJdbcAdapter(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void enqueue(String tenantId, String ownerUsername, String plan, Instant now) {
        transaction(dataSource, connection -> {
            if (find(connection, tenantId).isEmpty()) {
                update(connection, "INSERT INTO public.sandbox_provisioning (tenant_id, owner_username, plan, state, attempts, "
                                + "next_attempt_at, created_at) VALUES (?, ?, ?, ?, 0, ?, ?)",
                        tenantId, ownerUsername, plan, State.PENDING.name(), now.toEpochMilli(), now.toEpochMilli());
            }
            return null;
        });
    }

    @Override
    public void resetToPending(String tenantId, String ownerUsername, Instant now) {
        long nowMs = now.toEpochMilli();
        transaction(dataSource, connection -> {
            boolean isPostgres = connection.getMetaData().getDatabaseProductName()
                    .toLowerCase(Locale.ROOT).contains("postgres");
            if (isPostgres) {
                update(connection,
                        "INSERT INTO public.sandbox_provisioning (tenant_id, owner_username, plan, state, attempts, "
                                + "next_attempt_at, created_at) VALUES (?, ?, NULL, ?, 0, ?, ?) "
                                + "ON CONFLICT (tenant_id) DO UPDATE SET owner_username = EXCLUDED.owner_username, "
                                + "state = EXCLUDED.state, attempts = 0, last_error = NULL, "
                                + "next_attempt_at = EXCLUDED.next_attempt_at, claimed_at = NULL, done_at = NULL",
                        tenantId, ownerUsername, State.PENDING.name(), nowMs, nowMs);
            } else {
                update(connection,
                        "MERGE INTO public.sandbox_provisioning (tenant_id, owner_username, plan, state, attempts, "
                                + "last_error, next_attempt_at, claimed_at, created_at, done_at) KEY (tenant_id) "
                                + "VALUES (?, ?, NULL, ?, 0, NULL, ?, NULL, ?, NULL)",
                        tenantId, ownerUsername, State.PENDING.name(), nowMs, nowMs);
            }
            return null;
        });
    }

    @Override
    public boolean claim(String tenantId, Instant now) {
        long expiredBefore = now.minus(CLAIM_LEASE).toEpochMilli();
        return transaction(dataSource, connection -> {
            int updated = update(connection, "UPDATE public.sandbox_provisioning SET claimed_at = ? "
                    + "WHERE tenant_id = ? AND state = ? AND (claimed_at IS NULL OR claimed_at < ?)",
                    now.toEpochMilli(), tenantId, State.PENDING.name(), expiredBefore);
            return updated > 0;
        });
    }

    @Override
    public List<Entry> due(Instant now, int limit) {
        return transaction(dataSource, connection -> {
            List<Entry> due = new ArrayList<>();
            long expiredBefore = now.minus(CLAIM_LEASE).toEpochMilli();
            try (var query = statement(connection, SELECT + "WHERE p.state = ? AND p.next_attempt_at <= ? "
                    + "AND (p.claimed_at IS NULL OR p.claimed_at < ?) "
                    + "ORDER BY p.created_at LIMIT " + Math.max(1, limit),
                    State.PENDING.name(), now.toEpochMilli(), expiredBefore);
                 var rows = query.executeQuery()) {
                while (rows.next()) {
                    due.add(entry(rows));
                }
            }
            return due;
        });
    }

    @Override
    public Optional<Entry> find(String tenantId) {
        return transaction(dataSource, connection -> find(connection, tenantId));
    }

    @Override
    public void done(String tenantId, Instant now) {
        transaction(dataSource, connection -> update(connection, "UPDATE public.sandbox_provisioning SET state = ?, "
                + "last_error = NULL, done_at = ?, claimed_at = NULL WHERE tenant_id = ?", State.DONE.name(), now.toEpochMilli(), tenantId));
    }

    @Override
    public void failed(String tenantId, String error, Instant nextAttempt) {
        String reason = error == null ? null : error.substring(0, Math.min(500, error.length()));
        transaction(dataSource, connection -> update(connection, "UPDATE public.sandbox_provisioning SET attempts = attempts + 1, "
                + "last_error = ?, next_attempt_at = ?, claimed_at = NULL WHERE tenant_id = ? AND state = ?", reason,
                nextAttempt.toEpochMilli(), tenantId, State.PENDING.name()));
    }

    private static Optional<Entry> find(Connection connection, String tenantId) throws SQLException {
        try (var query = statement(connection, SELECT + "WHERE p.tenant_id = ?", tenantId);
             var rows = query.executeQuery()) {
            return rows.next() ? Optional.of(entry(rows)) : Optional.empty();
        }
    }

    @Override
    public long countPending() {
        return transaction(dataSource, connection -> {
            try (var query = statement(connection, "SELECT COUNT(*) FROM public.sandbox_provisioning WHERE state = 'PENDING'");
                 var rows = query.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        });
    }

    private static Entry entry(ResultSet rows) throws SQLException {
        Object verifiedRaw = rows.getObject(10);
        Instant verifiedAt = verifiedRaw instanceof Number n ? Instant.ofEpochMilli(n.longValue()) : null;
        return new Entry(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
                State.valueOf(rows.getString(5)), rows.getInt(6), rows.getString(7), Instant.ofEpochMilli(rows.getLong(8)),
                rows.getString(9), verifiedAt, rows.getString(11));
    }
}
