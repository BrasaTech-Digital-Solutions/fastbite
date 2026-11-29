package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.PendingSandboxOwnerDeletionPort;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.statement;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.transaction;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.update;

@Component
public class PendingSandboxOwnerDeletionJdbcAdapter implements PendingSandboxOwnerDeletionPort {

    private final DataSource source;

    public PendingSandboxOwnerDeletionJdbcAdapter(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public void enqueue(
            String ownerUsername,
            Action action,
            Instant eraseAfter,
            String lastError,
            Instant now,
            Instant nextAttemptAt) {
        String clipped = clip(lastError);
        Timestamp nowTs = Timestamp.from(now);
        Timestamp nextTs = Timestamp.from(nextAttemptAt);
        Timestamp eraseTs = eraseAfter == null ? null : Timestamp.from(eraseAfter);
        transaction(source, c -> {
            boolean isPostgres = c.getMetaData().getDatabaseProductName()
                    .toLowerCase(Locale.ROOT).contains("postgres");
            if (isPostgres) {
                update(c,
                        """
                        INSERT INTO public.pending_sandbox_owner_deletions
                            (owner_username, action, erase_after, attempts, next_attempt_at, claimed_at, last_error, created_at, updated_at)
                        VALUES (?, ?, ?, 1, ?, NULL, ?, ?, ?)
                        ON CONFLICT (owner_username) DO UPDATE SET
                            action = EXCLUDED.action,
                            erase_after = EXCLUDED.erase_after,
                            next_attempt_at = EXCLUDED.next_attempt_at,
                            claimed_at = NULL,
                            last_error = EXCLUDED.last_error,
                            updated_at = EXCLUDED.updated_at
                        """,
                        ownerUsername, action.name(), eraseTs, nextTs, clipped, nowTs, nowTs);
            } else {
                int updated = update(c,
                        """
                        UPDATE public.pending_sandbox_owner_deletions
                        SET action = ?, erase_after = ?, next_attempt_at = ?, claimed_at = NULL, last_error = ?, updated_at = ?
                        WHERE owner_username = ?
                        """,
                        action.name(), eraseTs, nextTs, clipped, nowTs, ownerUsername);
                if (updated == 0) {
                    update(c,
                            """
                            INSERT INTO public.pending_sandbox_owner_deletions
                                (owner_username, action, erase_after, attempts, next_attempt_at, claimed_at, last_error, created_at, updated_at)
                            VALUES (?, ?, ?, 1, ?, NULL, ?, ?, ?)
                            """,
                            ownerUsername, action.name(), eraseTs, nextTs, clipped, nowTs, nowTs);
                }
            }
            return null;
        });
    }

    @Override
    public List<PendingOwnerSync> due(Instant now, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return transaction(source, c -> {
            List<PendingOwnerSync> items = new ArrayList<>();
            try (var q = statement(c,
                    """
                    SELECT owner_username, action, erase_after, attempts, next_attempt_at, last_error
                    FROM public.pending_sandbox_owner_deletions
                    WHERE next_attempt_at <= ?
                      AND (claimed_at IS NULL OR claimed_at < ?)
                    ORDER BY next_attempt_at ASC
                    LIMIT ?
                    """,
                    Timestamp.from(now), Timestamp.from(now.minusSeconds(15 * 60L)), safeLimit);
                 var r = q.executeQuery()) {
                while (r.next()) {
                    Timestamp eraseTs = r.getTimestamp("erase_after");
                    items.add(new PendingOwnerSync(
                            r.getString("owner_username"),
                            Action.valueOf(r.getString("action")),
                            eraseTs == null ? null : eraseTs.toInstant(),
                            r.getInt("attempts"),
                            r.getTimestamp("next_attempt_at").toInstant(),
                            r.getString("last_error")));
                }
            }
            return items;
        });
    }

    @Override
    public boolean claim(String ownerUsername, Instant now, Instant staleBefore) {
        return transaction(source, c -> update(c,
                """
                UPDATE public.pending_sandbox_owner_deletions
                SET claimed_at = ?, updated_at = ?
                WHERE owner_username = ?
                  AND next_attempt_at <= ?
                  AND (claimed_at IS NULL OR claimed_at <= ?)
                """,
                Timestamp.from(now), Timestamp.from(now), ownerUsername,
                Timestamp.from(now), Timestamp.from(staleBefore)) == 1);
    }

    @Override
    public void markDone(String ownerUsername) {
        transaction(source, c -> {
            update(c, "DELETE FROM public.pending_sandbox_owner_deletions WHERE owner_username = ?", ownerUsername);
            return null;
        });
    }

    @Override
    public void reschedule(String ownerUsername, int attempts, Instant nextAttemptAt, String lastError, Instant now) {
        transaction(source, c -> {
            update(c,
                    """
                    UPDATE public.pending_sandbox_owner_deletions
                    SET attempts = ?, next_attempt_at = ?, last_error = ?, claimed_at = NULL, updated_at = ?
                    WHERE owner_username = ?
                    """,
                    attempts, Timestamp.from(nextAttemptAt), clip(lastError), Timestamp.from(now), ownerUsername);
            return null;
        });
    }

    @Override
    public long countPending() {
        return transaction(source, c -> {
            try (var q = statement(c, "SELECT COUNT(*) FROM public.pending_sandbox_owner_deletions");
                 var r = q.executeQuery()) {
                return r.next() ? r.getLong(1) : 0L;
            }
        });
    }

    private static String clip(String message) {
        if (message == null) {
            return null;
        }
        return message.length() <= 500 ? message : message.substring(0, 500);
    }
}
