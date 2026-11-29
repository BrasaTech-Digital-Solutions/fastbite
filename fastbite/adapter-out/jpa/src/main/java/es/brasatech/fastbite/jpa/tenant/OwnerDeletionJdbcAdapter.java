package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.OwnerDeletionPort;
import es.brasatech.fastbite.domain.tenant.PendingOwnerDeletion;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.statement;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.transaction;
import static es.brasatech.fastbite.jpa.tenant.RegistrationJdbc.update;

@Component
public class OwnerDeletionJdbcAdapter implements OwnerDeletionPort {

    private final DataSource source;

    public OwnerDeletionJdbcAdapter(DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public boolean ownerExists(String ownerUsername) {
        return transaction(source, c -> {
            try (var q = statement(c, "SELECT 1 FROM public.users WHERE username = ?", ownerUsername);
                 var r = q.executeQuery()) {
                return r.next();
            }
        });
    }

    @Override
    public Optional<PendingOwnerDeletion> findPending(String ownerUsername) {
        return transaction(source, c -> {
            try (var q = statement(c,
                    """
                    SELECT owner_username, requested_by, reason, requested_at, erase_after, erased_at
                    FROM public.pending_owner_deletions
                    WHERE owner_username = ?
                    """,
                    ownerUsername);
                 var r = q.executeQuery()) {
                if (!r.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapRow(r));
            }
        });
    }

    @Override
    public List<PendingOwnerDeletion> listPending() {
        return transaction(source, c -> {
            List<PendingOwnerDeletion> rows = new ArrayList<>();
            try (var q = statement(c,
                    """
                    SELECT owner_username, requested_by, reason, requested_at, erase_after, erased_at
                    FROM public.pending_owner_deletions
                    WHERE erased_at IS NULL
                    ORDER BY erase_after ASC
                    """);
                 var r = q.executeQuery()) {
                while (r.next()) {
                    rows.add(mapRow(r));
                }
            }
            return rows;
        });
    }

    @Override
    public void scheduleDeletion(String ownerUsername, String requestedBy, String reason, Instant requestedAt, Instant eraseAfter) {
        Timestamp reqTs = Timestamp.from(requestedAt);
        Timestamp eraseTs = Timestamp.from(eraseAfter);
        String clippedReason = reason == null ? "" : (reason.length() <= 500 ? reason : reason.substring(0, 500));
        transaction(source, c -> {
            boolean isPostgres = isPostgres(c);
            if (isPostgres) {
                update(c,
                        """
                        INSERT INTO public.pending_owner_deletions
                            (owner_username, requested_by, reason, requested_at, erase_after, erased_at, claim_token, claim_expires_at)
                        VALUES (?, ?, ?, ?, ?, NULL, NULL, NULL)
                        ON CONFLICT (owner_username) DO UPDATE SET
                            requested_by = EXCLUDED.requested_by,
                            reason = EXCLUDED.reason,
                            requested_at = EXCLUDED.requested_at,
                            erase_after = EXCLUDED.erase_after,
                            erased_at = NULL,
                            claim_token = NULL,
                            claim_expires_at = NULL
                        """,
                        ownerUsername, requestedBy, clippedReason, reqTs, eraseTs);
            } else {
                int updated = update(c,
                        """
                        UPDATE public.pending_owner_deletions
                        SET requested_by = ?, reason = ?, requested_at = ?, erase_after = ?,
                            erased_at = NULL, claim_token = NULL, claim_expires_at = NULL
                        WHERE owner_username = ?
                        """,
                        requestedBy, clippedReason, reqTs, eraseTs, ownerUsername);
                if (updated == 0) {
                    update(c,
                            """
                            INSERT INTO public.pending_owner_deletions
                                (owner_username, requested_by, reason, requested_at, erase_after, erased_at, claim_token, claim_expires_at)
                            VALUES (?, ?, ?, ?, ?, NULL, NULL, NULL)
                            """,
                            ownerUsername, requestedBy, clippedReason, reqTs, eraseTs);
                }
            }
            return null;
        });
    }

    @Override
    public boolean cancelDeletion(String ownerUsername, Instant now) {
        Timestamp nowTs = Timestamp.from(now);
        return transaction(source, c -> update(c,
                """
                DELETE FROM public.pending_owner_deletions
                WHERE owner_username = ?
                  AND erased_at IS NULL
                  AND erase_after > ?
                  AND (claim_expires_at IS NULL OR claim_expires_at <= ?)
                """,
                ownerUsername, nowTs, nowTs) == 1);
    }

    @Override
    public List<PendingOwnerDeletion> dueForErase(Instant now, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        Timestamp nowTs = Timestamp.from(now);
        return transaction(source, c -> {
            List<PendingOwnerDeletion> rows = new ArrayList<>();
            try (var q = statement(c,
                    """
                    SELECT owner_username, requested_by, reason, requested_at, erase_after, erased_at
                    FROM public.pending_owner_deletions
                    WHERE erased_at IS NULL
                      AND erase_after <= ?
                      AND (claim_expires_at IS NULL OR claim_expires_at <= ?)
                    ORDER BY erase_after ASC
                    LIMIT ?
                    """,
                    nowTs, nowTs, safeLimit);
                 var r = q.executeQuery()) {
                while (r.next()) {
                    rows.add(mapRow(r));
                }
            }
            return rows;
        });
    }

    @Override
    public boolean claimForErase(String ownerUsername, String claimToken, Instant now, Instant leaseUntil) {
        Timestamp nowTs = Timestamp.from(now);
        return transaction(source, c -> update(c,
                """
                UPDATE public.pending_owner_deletions
                SET claim_token = ?, claim_expires_at = ?
                WHERE owner_username = ?
                  AND erased_at IS NULL
                  AND erase_after <= ?
                  AND (claim_expires_at IS NULL OR claim_expires_at <= ?)
                """,
                claimToken, Timestamp.from(leaseUntil), ownerUsername, nowTs, nowTs) == 1);
    }

    @Override
    public void releaseClaim(String ownerUsername, String claimToken) {
        transaction(source, c -> {
            update(c,
                    """
                    UPDATE public.pending_owner_deletions
                    SET claim_token = NULL, claim_expires_at = NULL
                    WHERE owner_username = ? AND claim_token = ?
                    """,
                    ownerUsername, claimToken);
            return null;
        });
    }

    @Override
    public boolean eraseClaimedOwnerAccount(String ownerUsername, String claimToken, Instant erasedAt) {
        return transaction(source, c -> {
            int marked = update(c,
                    """
                    UPDATE public.pending_owner_deletions
                    SET erased_at = ?, claim_token = NULL, claim_expires_at = NULL
                    WHERE owner_username = ?
                      AND erased_at IS NULL
                      AND claim_token = ?
                    """,
                    Timestamp.from(erasedAt), ownerUsername, claimToken);
            if (marked != 1) {
                return false;
            }
            deleteOwnerRowsInTransaction(c, ownerUsername);
            return true;
        });
    }

    @Override
    public void eraseOwnerAccount(String ownerUsername) {
        transaction(source, c -> {
            deleteOwnerRowsInTransaction(c, ownerUsername);
            return null;
        });
    }

    @Override
    public void recordSandboxUndoWatermark(String ownerUsername, long seq, Instant now) {
        Timestamp nowTs = Timestamp.from(now);
        transaction(source, c -> {
            if (isPostgres(c)) {
                update(c,
                        """
                        INSERT INTO public.sandbox_owner_deletion_watermarks (owner_username, last_undo_seq, updated_at)
                        VALUES (?, ?, ?)
                        ON CONFLICT (owner_username) DO UPDATE SET
                            last_undo_seq = GREATEST(public.sandbox_owner_deletion_watermarks.last_undo_seq, EXCLUDED.last_undo_seq),
                            updated_at = EXCLUDED.updated_at
                        """,
                        ownerUsername, seq, nowTs);
            } else {
                long existing = findWatermark(c, ownerUsername);
                long nextSeq = Math.max(existing, seq);
                int updated = update(c,
                        """
                        UPDATE public.sandbox_owner_deletion_watermarks
                        SET last_undo_seq = ?, updated_at = ?
                        WHERE owner_username = ?
                        """,
                        nextSeq, nowTs, ownerUsername);
                if (updated == 0) {
                    update(c,
                            """
                            INSERT INTO public.sandbox_owner_deletion_watermarks (owner_username, last_undo_seq, updated_at)
                            VALUES (?, ?, ?)
                            """,
                            ownerUsername, nextSeq, nowTs);
                }
            }
            return null;
        });
    }

    @Override
    public long findSandboxUndoWatermark(String ownerUsername) {
        return transaction(source, c -> findWatermark(c, ownerUsername));
    }

    private static long findWatermark(Connection c, String ownerUsername) throws SQLException {
        try (var q = statement(c,
                "SELECT last_undo_seq FROM public.sandbox_owner_deletion_watermarks WHERE owner_username = ?",
                ownerUsername);
             var r = q.executeQuery()) {
            return r.next() ? r.getLong(1) : 0L;
        }
    }

    /**
     * Deletes the owner's platform account and dependent rows using only real columns across
     * PostgreSQL and H2, with no swallowed SQL errors that could abort the transaction.
     */
    private static void deleteOwnerRowsInTransaction(Connection c, String ownerUsername) throws SQLException {
        String userId = null;
        String email = null;
        try (var q = statement(c, "SELECT id, email FROM public.users WHERE username = ?", ownerUsername);
             var r = q.executeQuery()) {
            if (r.next()) {
                userId = r.getString(1);
                email = r.getString(2);
            }
        }
        // Always clean up sessions and username-keyed rows even if user row was already removed.
        update(c, "DELETE FROM public.spring_session WHERE principal_name = ?", ownerUsername);
        if (userId != null) {
            update(c,
                    """
                    DELETE FROM public.account_tokens
                    WHERE subject_id = ? OR subject_id = ?
                       OR subject_id IN (SELECT checkout_id FROM public.owner_setup_tokens WHERE user_id = ? OR username = ?)
                    """,
                    ownerUsername, userId, userId, ownerUsername);
            update(c, "DELETE FROM public.owner_setup_tokens WHERE user_id = ? OR username = ?", userId, ownerUsername);
        } else {
            update(c,
                    """
                    DELETE FROM public.account_tokens
                    WHERE subject_id = ?
                       OR subject_id IN (SELECT checkout_id FROM public.owner_setup_tokens WHERE username = ?)
                    """,
                    ownerUsername, ownerUsername);
            update(c, "DELETE FROM public.owner_setup_tokens WHERE username = ?", ownerUsername);
        }
        if (email != null && !email.isBlank()) {
            update(c, "DELETE FROM public.account_email_limits WHERE subject_key = ? OR subject_key = ?", ownerUsername, email);
        } else {
            update(c, "DELETE FROM public.account_email_limits WHERE subject_key = ?", ownerUsername);
        }
        update(c, "DELETE FROM public.owner_appearance WHERE owner_username = ?", ownerUsername);
        update(c, "DELETE FROM public.legal_acceptances WHERE username = ?", ownerUsername);
        update(c, "DELETE FROM public.pending_sandbox_session_invalidations WHERE owner_username = ?", ownerUsername);
        if (userId != null) {
            update(c, "DELETE FROM public.user_roles WHERE user_id = ?", userId);
            update(c, "DELETE FROM public.users WHERE id = ?", userId);
        }
    }

    private static boolean isPostgres(Connection c) throws SQLException {
        return c.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT).contains("postgres");
    }

    private static PendingOwnerDeletion mapRow(ResultSet r) throws SQLException {
        Timestamp erased = r.getTimestamp("erased_at");
        return new PendingOwnerDeletion(
                r.getString("owner_username"),
                r.getString("requested_by"),
                r.getString("reason"),
                r.getTimestamp("requested_at").toInstant(),
                r.getTimestamp("erase_after").toInstant(),
                erased == null ? null : erased.toInstant());
    }
}
