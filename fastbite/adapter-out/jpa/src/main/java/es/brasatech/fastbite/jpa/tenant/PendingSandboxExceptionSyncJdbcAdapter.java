package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.PendingSandboxExceptionSyncPort;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.statement;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.transaction;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.update;

@Component
public class PendingSandboxExceptionSyncJdbcAdapter implements PendingSandboxExceptionSyncPort {

    private final DataSource source;

    public PendingSandboxExceptionSyncJdbcAdapter(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public void enqueue(UUID exceptionId, Action action, String lastError, Instant now, Instant nextAttemptAt) {
        Objects.requireNonNull(exceptionId, "exceptionId");
        Objects.requireNonNull(action, "action");
        String trimmedError = truncate(lastError);
        transaction(source, c -> {
            int updated = update(c,
                    """
                    UPDATE public.pending_sandbox_exception_syncs
                    SET action = ?, next_attempt_at = ?, claimed_at = NULL, last_error = ?, updated_at = ?
                    WHERE exception_id = ?
                    """,
                    action.name(), Timestamp.from(nextAttemptAt), trimmedError, Timestamp.from(now), exceptionId);
            if (updated == 0) {
                update(c,
                        """
                        INSERT INTO public.pending_sandbox_exception_syncs
                            (exception_id, action, attempts, next_attempt_at, claimed_at, last_error, created_at, updated_at)
                        VALUES (?, ?, 0, ?, NULL, ?, ?, ?)
                        """,
                        exceptionId, action.name(), Timestamp.from(nextAttemptAt),
                        trimmedError, Timestamp.from(now), Timestamp.from(now));
            }
            return null;
        });
    }

    @Override
    public List<PendingSync> due(Instant now, int limit) {
        int safeLimit = Math.max(1, limit);
        return transaction(source, c -> {
            List<PendingSync> items = new ArrayList<>();
            try (var q = statement(c,
                    """
                    SELECT exception_id, action, attempts, next_attempt_at, last_error
                    FROM public.pending_sandbox_exception_syncs
                    WHERE next_attempt_at <= ?
                      AND (claimed_at IS NULL OR claimed_at < ?)
                    ORDER BY next_attempt_at ASC
                    LIMIT ?
                    """,
                    Timestamp.from(now), Timestamp.from(now.minusSeconds(15 * 60L)), safeLimit);
                 var r = q.executeQuery()) {
                while (r.next()) {
                    Object rawId = r.getObject("exception_id");
                    UUID id = rawId instanceof UUID u ? u : UUID.fromString(r.getString("exception_id"));
                    items.add(new PendingSync(
                            id,
                            Action.valueOf(r.getString("action")),
                            r.getInt("attempts"),
                            r.getTimestamp("next_attempt_at").toInstant(),
                            r.getString("last_error")));
                }
            }
            return items;
        });
    }

    @Override
    public boolean claim(UUID exceptionId, Instant now, Instant staleBefore) {
        return transaction(source, c -> update(c,
                """
                UPDATE public.pending_sandbox_exception_syncs
                SET claimed_at = ?, updated_at = ?
                WHERE exception_id = ?
                  AND (claimed_at IS NULL OR claimed_at < ?)
                """,
                Timestamp.from(now), Timestamp.from(now), exceptionId, Timestamp.from(staleBefore)) > 0);
    }

    @Override
    public void reschedule(UUID exceptionId, int attempts, Instant nextAttemptAt, String lastError, Instant now) {
        transaction(source, c -> {
            update(c,
                    """
                    UPDATE public.pending_sandbox_exception_syncs
                    SET attempts = ?, next_attempt_at = ?, claimed_at = NULL, last_error = ?, updated_at = ?
                    WHERE exception_id = ?
                    """,
                    attempts, Timestamp.from(nextAttemptAt), truncate(lastError), Timestamp.from(now), exceptionId);
            return null;
        });
    }

    @Override
    public void markDone(UUID exceptionId) {
        if (exceptionId == null) {
            return;
        }
        transaction(source, c -> {
            update(c, "DELETE FROM public.pending_sandbox_exception_syncs WHERE exception_id = ?", exceptionId);
            return null;
        });
    }

    @Override
    public long countPending() {
        return transaction(source, c -> {
            try (var q = statement(c, "SELECT COUNT(*) FROM public.pending_sandbox_exception_syncs");
                 var r = q.executeQuery()) {
                return r.next() ? r.getLong(1) : 0L;
            }
        });
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= 500 ? s : s.substring(0, 500);
    }
}
