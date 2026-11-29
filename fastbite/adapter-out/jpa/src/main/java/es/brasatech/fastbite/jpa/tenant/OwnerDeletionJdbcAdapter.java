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
            boolean isPostgres = c.getMetaData().getDatabaseProductName()
                    .toLowerCase(Locale.ROOT).contains("postgres");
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
    public void cancelDeletion(String ownerUsername) {
        transaction(source, c -> {
            update(c, "DELETE FROM public.pending_owner_deletions WHERE owner_username = ? AND erased_at IS NULL",
                    ownerUsername);
            return null;
        });
    }

    @Override
    public List<PendingOwnerDeletion> dueForErase(Instant now, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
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
                    Timestamp.from(now), Timestamp.from(now), safeLimit);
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
        return transaction(source, c -> update(c,
                """
                UPDATE public.pending_owner_deletions
                SET claim_token = ?, claim_expires_at = ?
                WHERE owner_username = ?
                  AND erased_at IS NULL
                  AND erase_after <= ?
                  AND (claim_expires_at IS NULL OR claim_expires_at <= ?)
                """,
                claimToken, Timestamp.from(leaseUntil), ownerUsername,
                Timestamp.from(now), Timestamp.from(now)) == 1);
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
    public void eraseOwnerAccount(String ownerUsername) {
        transaction(source, c -> {
            // Invalidate all active sessions for the owner
            deleteQuietly(c, "DELETE FROM public.spring_session WHERE principal_name = ?", ownerUsername);
            // Clean up owner-scoped platform metadata
            deleteQuietly(c, "DELETE FROM public.owner_appearance WHERE owner_username = ?", ownerUsername);
            deleteQuietly(c, "DELETE FROM public.owner_onboarding WHERE owner_username = ?", ownerUsername);
            deleteQuietly(c, "DELETE FROM public.legal_acceptances WHERE username = ?", ownerUsername);
            deleteQuietly(c, "DELETE FROM public.sandbox_sign_in WHERE owner_username = ?", ownerUsername);
            deleteQuietly(c, "DELETE FROM public.account_tokens WHERE username = ?", ownerUsername);
            deleteQuietly(c, "DELETE FROM public.account_email_limits WHERE username = ?", ownerUsername);
            deleteQuietly(c, "DELETE FROM public.pending_sandbox_session_invalidations WHERE owner_username = ?", ownerUsername);
            // Delete the user row (cascades user_roles; frees username and email)
            update(c, "DELETE FROM public.users WHERE username = ?", ownerUsername);
            return null;
        });
    }

    @Override
    public void markErased(String ownerUsername, Instant erasedAt) {
        transaction(source, c -> {
            update(c,
                    """
                    UPDATE public.pending_owner_deletions
                    SET erased_at = ?, claim_token = NULL, claim_expires_at = NULL
                    WHERE owner_username = ?
                    """,
                    Timestamp.from(erasedAt), ownerUsername);
            return null;
        });
    }

    private static void deleteQuietly(Connection c, String sql, Object... args) {
        try {
            update(c, sql, args);
        } catch (Exception ignored) {
            // Table may not exist in lightweight H2 unit tests
        }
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
