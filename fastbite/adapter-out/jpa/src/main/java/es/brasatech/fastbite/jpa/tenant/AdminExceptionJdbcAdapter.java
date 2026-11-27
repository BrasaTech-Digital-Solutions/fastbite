package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.tenant.AdminExceptionStore;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.statement;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.transaction;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.update;

@Component
public class AdminExceptionJdbcAdapter implements AdminExceptionStore {

    private static final String SELECT_COLUMNS = """
            SELECT id, exception_type, target_type, target_id, int_value,
                   reason, created_by, created_at, expires_at, removed_by, removed_at
            FROM public.admin_exceptions
            """;

    private final DataSource source;

    public AdminExceptionJdbcAdapter(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public AdminException save(AdminException exception) {
        Objects.requireNonNull(exception, "exception");
        transaction(source, c -> {
            update(c,
                    """
                    INSERT INTO public.admin_exceptions (
                        id, exception_type, target_type, target_id, int_value,
                        reason, created_by, created_at, expires_at, removed_by, removed_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    exception.id(),
                    exception.type().name(),
                    exception.targetType().name(),
                    exception.targetId(),
                    exception.intValue(),
                    exception.reason(),
                    exception.createdBy(),
                    Timestamp.from(exception.createdAt()),
                    toTimestamp(exception.expiresAt()),
                    exception.removedBy(),
                    toTimestamp(exception.removedAt()));
            return null;
        });
        return exception;
    }

    @Override
    public void upsertMirrored(AdminException exception) {
        Objects.requireNonNull(exception, "exception");
        transaction(source, c -> {
            boolean exists;
            try (var q = statement(c, "SELECT id FROM public.admin_exceptions WHERE id = ?", exception.id());
                 var r = q.executeQuery()) {
                exists = r.next();
            }
            if (!exists) {
                update(c,
                        """
                        INSERT INTO public.admin_exceptions (
                            id, exception_type, target_type, target_id, int_value,
                            reason, created_by, created_at, expires_at, removed_by, removed_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        exception.id(),
                        exception.type().name(),
                        exception.targetType().name(),
                        exception.targetId(),
                        exception.intValue(),
                        exception.reason(),
                        exception.createdBy(),
                        Timestamp.from(exception.createdAt()),
                        toTimestamp(exception.expiresAt()),
                        exception.removedBy(),
                        toTimestamp(exception.removedAt()));
            } else if (exception.removedAt() != null && exception.removedBy() != null) {
                update(c,
                        """
                        UPDATE public.admin_exceptions
                        SET removed_by = ?, removed_at = ?
                        WHERE id = ? AND removed_at IS NULL
                        """,
                        exception.removedBy(), Timestamp.from(exception.removedAt()), exception.id());
            }
            return null;
        });
    }

    @Override
    public Optional<AdminException> findById(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return transaction(source, c -> {
            try (var q = statement(c, SELECT_COLUMNS + " WHERE id = ?", id);
                 var r = q.executeQuery()) {
                return r.next() ? Optional.of(map(r)) : Optional.empty();
            }
        });
    }

    @Override
    public boolean markRemoved(UUID id, String removedBy, Instant removedAt) {
        if (id == null || removedBy == null || removedBy.isBlank() || removedAt == null) {
            return false;
        }
        return transaction(source, c -> update(c,
                """
                UPDATE public.admin_exceptions
                SET removed_by = ?, removed_at = ?
                WHERE id = ? AND removed_at IS NULL
                """,
                removedBy, Timestamp.from(removedAt), id) > 0);
    }

    @Override
    public List<AdminException> findAll() {
        return transaction(source, c -> {
            List<AdminException> results = new ArrayList<>();
            try (var q = statement(c, SELECT_COLUMNS + " ORDER BY created_at DESC, id DESC");
                 var r = q.executeQuery()) {
                while (r.next()) {
                    results.add(map(r));
                }
            }
            return results;
        });
    }

    @Override
    public List<AdminException> findActive(Instant now) {
        Instant tsNow = now == null ? Instant.now() : now;
        return transaction(source, c -> {
            List<AdminException> results = new ArrayList<>();
            try (var q = statement(c,
                    SELECT_COLUMNS + """
                    WHERE removed_at IS NULL
                      AND (expires_at IS NULL OR expires_at > ?)
                      AND exception_type NOT IN ('NIF_TRIAL_RESET', 'NIF_TRIAL_GRANT_DAYS', 'ADMIN_DELETE_ON_BEHALF')
                    ORDER BY created_at DESC, id DESC
                    """,
                    Timestamp.from(tsNow));
                 var r = q.executeQuery()) {
                while (r.next()) {
                    results.add(map(r));
                }
            }
            return results;
        });
    }

    @Override
    public List<AdminException> findActiveForTarget(AdminExceptionTargetType targetType, String targetId, Instant now) {
        if (targetType == null || targetId == null || targetId.isBlank()) {
            return List.of();
        }
        Instant tsNow = now == null ? Instant.now() : now;
        return transaction(source, c -> {
            List<AdminException> results = new ArrayList<>();
            try (var q = statement(c,
                    SELECT_COLUMNS + """
                    WHERE target_type = ?
                      AND LOWER(target_id) = LOWER(?)
                      AND removed_at IS NULL
                      AND (expires_at IS NULL OR expires_at > ?)
                      AND exception_type NOT IN ('NIF_TRIAL_RESET', 'NIF_TRIAL_GRANT_DAYS', 'ADMIN_DELETE_ON_BEHALF')
                    ORDER BY created_at DESC, id DESC
                    """,
                    targetType.name(), targetId.strip(), Timestamp.from(tsNow));
                 var r = q.executeQuery()) {
                while (r.next()) {
                    results.add(map(r));
                }
            }
            return results;
        });
    }

    @Override
    public List<AdminException> findActiveByType(AdminExceptionType type, Instant now) {
        if (type == null) {
            return List.of();
        }
        Instant tsNow = now == null ? Instant.now() : now;
        return transaction(source, c -> {
            List<AdminException> results = new ArrayList<>();
            try (var q = statement(c,
                    SELECT_COLUMNS + """
                    WHERE exception_type = ?
                      AND removed_at IS NULL
                      AND (expires_at IS NULL OR expires_at > ?)
                    ORDER BY created_at DESC, id DESC
                    """,
                    type.name(), Timestamp.from(tsNow));
                 var r = q.executeQuery()) {
                while (r.next()) {
                    results.add(map(r));
                }
            }
            return results;
        });
    }

    private static AdminException map(ResultSet r) throws SQLException {
        Object rawId = r.getObject("id");
        UUID id = rawId instanceof UUID u ? u : UUID.fromString(r.getString("id"));
        Integer intValue = r.getObject("int_value") == null ? null : r.getInt("int_value");
        return new AdminException(
                id,
                AdminExceptionType.valueOf(r.getString("exception_type")),
                AdminExceptionTargetType.valueOf(r.getString("target_type")),
                r.getString("target_id"),
                intValue,
                r.getString("reason"),
                r.getString("created_by"),
                r.getTimestamp("created_at").toInstant(),
                toInstant(r.getTimestamp("expires_at")),
                r.getString("removed_by"),
                toInstant(r.getTimestamp("removed_at")));
    }

    private static Timestamp toTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
