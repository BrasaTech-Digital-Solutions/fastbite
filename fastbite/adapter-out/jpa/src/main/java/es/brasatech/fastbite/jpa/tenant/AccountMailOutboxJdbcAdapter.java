package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.mail.AccountMailOutboxPort;
import org.springframework.stereotype.Component;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Claims and token issuance commit before SMTP begins; stale leases can be reclaimed. */
@Component
public class AccountMailOutboxJdbcAdapter implements AccountMailOutboxPort {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AccountMailOutboxJdbcAdapter.class);
    private static final long LEASE_MS = Duration.ofMinutes(2).toMillis();
    private static final int MAX_ATTEMPTS = 5;
    private final DataSource source;
    public AccountMailOutboxJdbcAdapter(DataSource source) { this.source = source; }

    @Override public Cleanup cleanup(Instant now) {
        return transaction(connection -> {
            long cutoff = now.minus(Duration.ofDays(30)).toEpochMilli();
            // Legacy rows with no known finish time start retention on the first sweep.
            update(connection, "UPDATE public.account_email_outbox SET finished_at = COALESCE(sent_at, ?) WHERE state IN ('SENT', 'FAILED', 'CANCELLED') AND finished_at IS NULL", now.toEpochMilli());
            int tokens = update(connection, "DELETE FROM public.account_tokens WHERE (consumed_at IS NOT NULL AND consumed_at < ?) OR expires_at < ?", cutoff, cutoff);
            int limits = update(connection, "DELETE FROM public.account_email_limits WHERE sent_at < ?", cutoff);
            int outbox = update(connection, "DELETE FROM public.account_email_outbox WHERE state IN ('SENT', 'FAILED', 'CANCELLED') AND finished_at < ?", cutoff);
            return new Cleanup(tokens, limits, outbox);
        });
    }

    @Override public Optional<Claim> claim(Instant now) { return claim(null, now); }
    @Override public Optional<Claim> claimForSubject(String subjectId, Instant now) { return claim(subjectId, now); }

    @Override
    public Optional<Claim> claimSandboxPruning(Instant now) {
        return transaction(connection -> {
            String sql = "SELECT id, subject_id, attempts, purpose, payload FROM public.account_email_outbox "
                    + "WHERE purpose IN ('SANDBOX_PRUNE_IDLE_WARN', 'SANDBOX_PRUNE_PROMOTE_WARN1', 'SANDBOX_PRUNE_PROMOTE_WARN2', 'SANDBOX_PRUNE_PROMOTE_DEADLINE', 'SANDBOX_PRUNE_HIDDEN', 'SANDBOX_PRUNE_LIVE_DROPPED', 'SANDBOX_PRUNE_LIVE_ARCHIVED') AND "
                    + "((state = 'PENDING' AND available_at <= ?) OR (state = 'CLAIMED' AND claimed_at <= ?)) "
                    + "ORDER BY created_at FETCH FIRST 1 ROWS ONLY FOR UPDATE SKIP LOCKED";
            try (var query = statement(connection, sql, now.toEpochMilli(), now.toEpochMilli() - LEASE_MS);
                 var rows = query.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                String id = rows.getString(1), subject = rows.getString(2), claimId = UUID.randomUUID().toString();
                int attempts = rows.getInt(3) + 1;
                String purpose = rows.getString(4);
                String payload = rows.getString(5);
                if (attempts > MAX_ATTEMPTS) {
                    update(connection, "UPDATE public.account_email_outbox SET state = 'FAILED', finished_at = ?, claim_id = NULL, claimed_at = NULL WHERE id = ?", now.toEpochMilli(), id);
                    log.warn("Account email delivery failed: outbox={} purpose={} attempt={} reason=lease-expired state=FAILED", id, purpose, attempts - 1);
                    return Optional.empty();
                }
                update(connection, "UPDATE public.account_email_outbox SET state = 'CLAIMED', claim_id = ?, claimed_at = ?, attempts = ? WHERE id = ?", claimId, now.toEpochMilli(), attempts, id);
                return Optional.of(new Claim(id, claimId, subject, attempts, purpose, payload));
            }
        });
    }

    private Optional<Claim> claim(String subjectId, Instant now) {
        return transaction(connection -> {
            String sql = "SELECT id, subject_id, attempts, purpose, payload FROM public.account_email_outbox WHERE purpose IN ('OWNER_SETUP', 'SIGNUP_VERIFY', 'SIGNUP_NOTICE', 'OWNER_VERIFY', 'OWNER_EMAIL_NOTICE', 'PASSWORD_RESET', 'STAFF_VERIFY', 'VERIFACTU_ON_HOLD', 'VERIFACTU_OPENED', 'VERIFACTU_OPENED_TRIAL', 'VERIFACTU_OPENED_FREE', 'VERIFACTU_REOPENED', 'TRIAL_REMINDER_7D', 'TRIAL_REMINDER_1D', 'BRASATECH_INVOICE') AND "
                    + (subjectId == null ? "" : "subject_id = ? AND ")
                    + "((state = 'PENDING' AND available_at <= ?) OR (state = 'CLAIMED' AND claimed_at <= ?)) ORDER BY created_at FETCH FIRST 1 ROWS ONLY FOR UPDATE SKIP LOCKED";
            Object[] args = subjectId == null ? new Object[]{now.toEpochMilli(), now.toEpochMilli() - LEASE_MS}
                    : new Object[]{subjectId, now.toEpochMilli(), now.toEpochMilli() - LEASE_MS};
            try (var query = statement(connection, sql, args); var rows = query.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                String id = rows.getString(1), subject = rows.getString(2), claimId = UUID.randomUUID().toString();
                int attempts = rows.getInt(3) + 1;
                String purpose = rows.getString(4);
                String payload = rows.getString(5);
                if (attempts > MAX_ATTEMPTS) {
                    update(connection, "UPDATE public.account_email_outbox SET state = 'FAILED', finished_at = ?, claim_id = NULL, claimed_at = NULL WHERE id = ?", now.toEpochMilli(), id);
                    log.warn("Account email delivery failed: outbox={} purpose={} attempt={} reason=lease-expired state=FAILED", id, purpose, attempts - 1);
                    return Optional.empty();
                }
                update(connection, "UPDATE public.account_email_outbox SET state = 'CLAIMED', claim_id = ?, claimed_at = ?, attempts = ? WHERE id = ?", claimId, now.toEpochMilli(), attempts, id);
                return Optional.of(new Claim(id, claimId, subject, attempts, purpose, payload));
            }
        });
    }

    @Override public Optional<Recipient> issue(Claim claim, String hash, Instant now) {
        return transaction(connection -> {
            // Signup changes lock the reservation first; match their order to avoid a deadlock.
            if (!"OWNER_SETUP".equals(claim.purpose())) {
                try (var query = statement(connection, "SELECT id FROM public.signup_reservation_lock WHERE id = 1 FOR UPDATE"); var row = query.executeQuery()) {
                    if (!row.next()) throw new IllegalStateException("Signup lock is missing");
                }
            }
            String destination, language, subjectType, tenantId;
            try (var lock = statement(connection, "SELECT recipient_email, language, subject_type, tenant_id FROM public.account_email_outbox WHERE id = ? AND state = 'CLAIMED' AND claim_id = ? AND purpose = ? FOR UPDATE", claim.id(), claim.claimId(), claim.purpose()); var row = lock.executeQuery()) {
                if (!row.next()) return Optional.empty();
                destination = row.getString(1); language = row.getString(2); subjectType = row.getString(3); tenantId = row.getString(4);
            }
            String email, username, limitKey;
            if ("OWNER_SETUP".equals(claim.purpose())) {
                try (var query = statement(connection, "SELECT t.email, t.username, t.completed, COALESCE(u.account_language, 'en') FROM public.owner_setup_tokens t JOIN public.users u ON u.id = t.user_id WHERE t.checkout_id = ? FOR UPDATE", claim.subjectId()); var row = query.executeQuery()) {
                    if (!row.next() || row.getBoolean(3)) return cancel(connection, claim, now);
                    email = row.getString(1); username = row.getString(2); language = row.getString(4);
                }
                limitKey = claim.subjectId();
            } else if ("SIGNUP_VERIFY".equals(claim.purpose())) {
                try (var query = statement(connection, "SELECT email, username, language, expires_at FROM public.pending_registrations WHERE id = ? FOR UPDATE", claim.subjectId()); var row = query.executeQuery()) {
                    if (!row.next() || row.getLong(4) <= now.toEpochMilli() || !row.getString(1).equals(destination)) return cancel(connection, claim, now);
                    email = row.getString(1); username = row.getString(2); language = row.getString(3);
                }
                limitKey = "signup:" + email;
            } else if ("STAFF_VERIFY".equals(claim.purpose())) {
                if (!"STAFF".equals(subjectType) || tenantId == null || !tenantId.matches("[a-z0-9]{1,56}") || java.util.Set.of("default", "admin", "kebab").contains(tenantId)) return cancel(connection, claim, now);
                try (var query = statement(connection, "SELECT pending_email, username, COALESCE(account_language, 'en') FROM tenant_" + tenantId + ".users WHERE id = ? AND active = TRUE FOR UPDATE", claim.subjectId()); var row = query.executeQuery()) {
                    if (!row.next() || row.getString(1) == null || !row.getString(1).equals(destination)) return cancel(connection, claim, now);
                    email = row.getString(1); username = row.getString(2); language = row.getString(3);
                }
                limitKey = "STAFF:" + tenantId + ":" + claim.subjectId();
            } else if ("PASSWORD_RESET".equals(claim.purpose())) {
                String schema;
                if ("OWNER".equals(subjectType)) schema = "public";
                else if ("STAFF".equals(subjectType) && tenantId != null && tenantId.matches("[a-z0-9]{1,56}") && !java.util.Set.of("default", "admin", "kebab").contains(tenantId)) schema = "tenant_" + tenantId;
                else return cancel(connection, claim, now);
                try (var query = statement(connection, "SELECT email, username, COALESCE(account_language, 'en') FROM " + schema + ".users WHERE id = ? AND active = TRUE AND email_verified_at IS NOT NULL FOR UPDATE", claim.subjectId()); var row = query.executeQuery()) {
                    if (!row.next() || row.getString(1) == null || !row.getString(1).equals(destination)) return cancel(connection, claim, now);
                    email = row.getString(1); username = row.getString(2); language = row.getString(3);
                }
                limitKey = subjectType + ":" + (tenantId == null ? "" : tenantId + ":") + claim.subjectId();
            } else if ("OWNER_VERIFY".equals(claim.purpose())) {
                try (var query = statement(connection, "SELECT pending_email, username, COALESCE(account_language, 'en') FROM public.users WHERE id = ? FOR UPDATE", claim.subjectId()); var row = query.executeQuery()) {
                    if (!row.next() || row.getString(1) == null || !row.getString(1).equals(destination)) return cancel(connection, claim, now);
                    email = row.getString(1); username = row.getString(2); language = row.getString(3);
                }
                limitKey = "owner:" + claim.subjectId();
            } else if ("OWNER_EMAIL_NOTICE".equals(claim.purpose())) {
                try (var query = statement(connection, "SELECT username FROM public.users WHERE id = ? FOR UPDATE", claim.subjectId()); var row = query.executeQuery()) {
                    if (!row.next()) return cancel(connection, claim, now);
                    username = row.getString(1); email = destination;
                }
                limitKey = "owner:" + claim.subjectId();
            } else if ("SIGNUP_NOTICE".equals(claim.purpose())) {
                try (var query = statement(connection, "SELECT username, COALESCE(account_language, 'en') FROM public.users WHERE email = ? AND email_verified_at IS NOT NULL FOR UPDATE", destination); var row = query.executeQuery()) {
                    if (!row.next()) return cancel(connection, claim, now);
                    username = row.getString(1); language = row.getString(2); email = destination;
                }
                limitKey = "signup:" + email;
            } else if (isVerifactuPurpose(claim.purpose())) {
                try (var query = statement(connection,
                        "SELECT u.email, u.username, COALESCE(u.account_language, 'en') FROM public.tenant_locations l JOIN public.users u ON u.username = l.owner_username LEFT JOIN public.tenant_billing b ON b.tenant_id = l.tenant_id WHERE l.tenant_id = ? AND b.closed_at IS NULL AND u.active = TRUE AND u.email IS NOT NULL AND u.email_verified_at IS NOT NULL",
                        claim.subjectId()); var row = query.executeQuery()) {
                    if (!row.next()) return cancel(connection, claim, now);
                    email = row.getString(1); username = row.getString(2); language = row.getString(3);
                }
                limitKey = "verifactu:" + claim.subjectId();
            } else if (isTrialReminderPurpose(claim.purpose())) {
                // Only while the location is still on its local trial: a plan bought meanwhile cancels it.
                try (var query = statement(connection,
                        "SELECT u.email, u.username, COALESCE(u.account_language, 'en') FROM public.tenant_locations l JOIN public.users u ON u.username = l.owner_username JOIN public.tenant_billing b ON b.tenant_id = l.tenant_id WHERE l.tenant_id = ? AND l.pending_delete_at IS NULL AND b.status = 'LOCAL_TRIAL' AND b.closed_at IS NULL AND b.contract_ended_at IS NULL AND u.active = TRUE AND u.email IS NOT NULL AND u.email_verified_at IS NOT NULL",
                        claim.subjectId()); var row = query.executeQuery()) {
                    if (!row.next()) return cancel(connection, claim, now);
                    email = row.getString(1); username = row.getString(2); language = row.getString(3);
                }
                limitKey = "trial:" + claim.subjectId();
            } else if ("BRASATECH_INVOICE".equals(claim.purpose())) {
                // J52: a service email to the owner the invoice was issued to, at their verified address
                try (var query = statement(connection,
                        "SELECT u.email, u.username, COALESCE(u.account_language, 'es') FROM public.brasatech_invoices i JOIN public.users u ON u.username = i.owner_username WHERE i.id = ? AND u.active = TRUE AND u.email IS NOT NULL AND u.email_verified_at IS NOT NULL",
                        claim.subjectId()); var row = query.executeQuery()) {
                    if (!row.next()) return cancel(connection, claim, now);
                    email = row.getString(1); username = row.getString(2); language = row.getString(3);
                }
                limitKey = "invoice:" + claim.subjectId();
            } else if (isSandboxPruningPurpose(claim.purpose())) {
                String pendingCondition = "SANDBOX_PRUNE_HIDDEN".equals(claim.purpose()) ? "" : "AND l.pending_delete_at IS NULL ";
                try (var query = statement(connection,
                        "SELECT u.email, u.username, COALESCE(u.account_language, 'en') FROM public.tenant_locations l JOIN public.users u ON u.username = l.owner_username WHERE l.tenant_id = ? "
                                + pendingCondition + "AND u.active = TRUE AND u.email IS NOT NULL AND u.email_verified_at IS NOT NULL",
                        claim.subjectId()); var row = query.executeQuery()) {
                    if (!row.next()) return cancel(connection, claim, now);
                    email = row.getString(1); username = row.getString(2); language = row.getString(3);
                }
                limitKey = "sandbox_prune:" + claim.subjectId();
            } else return cancel(connection, claim, now);
            long time = now.toEpochMilli(), window = time - Duration.ofDays(1).toMillis();
            try (var query = statement(connection, "SELECT COUNT(*), MAX(sent_at), MIN(sent_at) FROM public.account_email_limits WHERE subject_key = ? AND purpose = ? AND sent_at > ?", limitKey, claim.purpose(), window); var row = query.executeQuery()) {
                row.next(); int count = row.getInt(1); long latest = row.getLong(2), first = row.getLong(3);
                if (count >= 5 || (count > 0 && latest + 60000 > time)) {
                    long next = Math.max(count >= 5 ? first + Duration.ofDays(1).toMillis() + 1 : 0, latest + 60000);
                    update(connection, "UPDATE public.account_email_outbox SET state = 'PENDING', claim_id = NULL, claimed_at = NULL, attempts = attempts - 1, available_at = ? WHERE id = ? AND claim_id = ?", next, claim.id(), claim.claimId());
                    return Optional.empty();
                }
            }
            if ("OWNER_SETUP".equals(claim.purpose())) {
                update(connection, "UPDATE public.owner_setup_tokens SET token_hash = ?, expires_at = ? WHERE checkout_id = ? AND completed = FALSE", hash, now.plus(Duration.ofHours(24)).toEpochMilli(), claim.subjectId());
            } else if ("SIGNUP_VERIFY".equals(claim.purpose())) {
                update(connection, "DELETE FROM public.account_tokens WHERE purpose = 'SIGNUP_VERIFY' AND subject_type = 'PENDING' AND subject_id = ?", claim.subjectId());
                update(connection, "INSERT INTO public.account_tokens (token_hash, purpose, subject_type, subject_id, email, created_at, expires_at) VALUES (?, 'SIGNUP_VERIFY', 'PENDING', ?, ?, ?, ?)", hash, claim.subjectId(), email, time, now.plus(Duration.ofHours(48)).toEpochMilli());
            }
            if ("OWNER_VERIFY".equals(claim.purpose())) {
                update(connection, "DELETE FROM public.account_tokens WHERE purpose = 'OWNER_VERIFY' AND subject_type = 'OWNER' AND subject_id = ? AND consumed_at IS NULL", claim.subjectId());
                update(connection, "INSERT INTO public.account_tokens (token_hash, purpose, subject_type, subject_id, email, created_at, expires_at) VALUES (?, 'OWNER_VERIFY', 'OWNER', ?, ?, ?, ?)", hash, claim.subjectId(), email, time, now.plus(Duration.ofHours(48)).toEpochMilli());
            }
            if ("STAFF_VERIFY".equals(claim.purpose())) {
                update(connection, "DELETE FROM public.account_tokens WHERE purpose = 'STAFF_VERIFY' AND subject_type = 'STAFF' AND subject_id = ? AND tenant_id = ? AND consumed_at IS NULL", claim.subjectId(), tenantId);
                update(connection, "INSERT INTO public.account_tokens (token_hash, purpose, subject_type, subject_id, tenant_id, email, created_at, expires_at) VALUES (?, 'STAFF_VERIFY', 'STAFF', ?, ?, ?, ?, ?)", hash, claim.subjectId(), tenantId, email, time, now.plus(Duration.ofHours(48)).toEpochMilli());
            }
            if ("PASSWORD_RESET".equals(claim.purpose())) {
                update(connection, "DELETE FROM public.account_tokens WHERE purpose = 'PASSWORD_RESET' AND subject_type = ? AND subject_id = ? AND consumed_at IS NULL", subjectType, claim.subjectId());
                update(connection, "INSERT INTO public.account_tokens (token_hash, purpose, subject_type, subject_id, tenant_id, email, created_at, expires_at) VALUES (?, 'PASSWORD_RESET', ?, ?, ?, ?, ?, ?)", hash, subjectType, claim.subjectId(), tenantId, email, time, now.plus(Duration.ofHours(1)).toEpochMilli());
            }
            update(connection, "INSERT INTO public.account_email_limits (id, subject_key, purpose, sent_at) VALUES (?, ?, ?, ?)", UUID.randomUUID().toString(), limitKey, claim.purpose(), time);
            return Optional.of(new Recipient(email, username, language));
        });
    }
    private static Optional<Recipient> cancel(Connection connection, Claim claim, Instant now) throws SQLException {
        update(connection, "UPDATE public.account_email_outbox SET state = 'CANCELLED', finished_at = ?, claim_id = NULL, claimed_at = NULL WHERE id = ? AND claim_id = ?", now.toEpochMilli(), claim.id(), claim.claimId());
        return Optional.empty();
    }

    @Override public void sent(Claim claim, Instant now) {
        transaction(connection -> {
            update(connection, "UPDATE public.account_email_outbox SET state = 'SENT', sent_at = ?, finished_at = ?, claim_id = NULL, claimed_at = NULL WHERE id = ? AND state = 'CLAIMED' AND claim_id = ?", now.toEpochMilli(), now.toEpochMilli(), claim.id(), claim.claimId());
            return null;
        });
    }
    @Override public String failed(Claim claim, Instant now) {
        return transaction(connection -> {
            long backoff = Duration.ofMinutes(1L << Math.min(claim.attempts() - 1, 5)).toMillis();
            String state = claim.attempts() >= MAX_ATTEMPTS ? "FAILED" : "PENDING";
            int updated = update(connection, "UPDATE public.account_email_outbox SET state = ?, available_at = ?, finished_at = ?, claim_id = NULL, claimed_at = NULL WHERE id = ? AND state = 'CLAIMED' AND claim_id = ?", state, now.toEpochMilli() + backoff, "FAILED".equals(state) ? now.toEpochMilli() : null, claim.id(), claim.claimId());
            return updated == 1 ? state : "STALE";
        });
    }

    private static boolean isVerifactuPurpose(String purpose) {
        return "VERIFACTU_ON_HOLD".equals(purpose)
                || "VERIFACTU_OPENED".equals(purpose)
                || "VERIFACTU_OPENED_TRIAL".equals(purpose)
                || "VERIFACTU_OPENED_FREE".equals(purpose)
                || "VERIFACTU_REOPENED".equals(purpose);
    }

    private static boolean isTrialReminderPurpose(String purpose) {
        return "TRIAL_REMINDER_7D".equals(purpose) || "TRIAL_REMINDER_1D".equals(purpose);
    }

    @Override
    public boolean enqueueTrialReminder(String tenantId, String purpose, Instant trialEndsAt, String payload, Instant now) {
        if (tenantId == null || tenantId.isBlank() || !isTrialReminderPurpose(purpose) || trialEndsAt == null) {
            return false;
        }
        String normalizedTenant = tenantId.strip();
        Instant effectiveNow = now == null ? Instant.now() : now;
        boolean last = "TRIAL_REMINDER_1D".equals(purpose);
        String column = last ? "trial_reminder_1d_sent_at" : "trial_reminder_7d_sent_at";
        // A stamp older than this was made for an earlier trial end, before the trial was extended.
        Instant sentForThisEnd = trialEndsAt.minus(Duration.ofDays(last ? 2 : 8));
        return transaction(connection -> {
            int stamped = update(connection,
                    "UPDATE public.tenant_billing SET " + column + " = ? WHERE tenant_id = ? AND status = 'LOCAL_TRIAL' "
                            + "AND closed_at IS NULL AND contract_ended_at IS NULL AND (" + column + " IS NULL OR " + column + " < ?)",
                    Timestamp.from(effectiveNow), normalizedTenant, Timestamp.from(sentForThisEnd));
            if (stamped != 1) {
                return false;
            }
            String email;
            String language;
            try (var query = statement(connection,
                    "SELECT u.email, COALESCE(u.account_language, 'en') FROM public.tenant_locations l JOIN public.users u ON u.username = l.owner_username WHERE l.tenant_id = ? AND l.pending_delete_at IS NULL AND u.active = TRUE AND u.email IS NOT NULL AND u.email_verified_at IS NOT NULL",
                    normalizedTenant); var row = query.executeQuery()) {
                if (!row.next()) {
                    // Stamped anyway: there is no address to remind, and the job must not retry every run.
                    return false;
                }
                email = row.getString(1);
                language = row.getString(2);
            }
            long time = effectiveNow.toEpochMilli();
            update(connection,
                    "INSERT INTO public.account_email_outbox (id, purpose, subject_type, subject_id, tenant_id, language, recipient_email, payload, state, attempts, available_at, created_at) VALUES (?, ?, 'LOCATION', ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?)",
                    UUID.randomUUID().toString(), purpose, normalizedTenant, normalizedTenant, language, email, payload, time, time);
            return true;
        });
    }

    private static boolean isSandboxPruningPurpose(String purpose) {
        return "SANDBOX_PRUNE_IDLE_WARN".equals(purpose)
                || "SANDBOX_PRUNE_PROMOTE_WARN1".equals(purpose)
                || "SANDBOX_PRUNE_PROMOTE_WARN2".equals(purpose)
                || "SANDBOX_PRUNE_PROMOTE_DEADLINE".equals(purpose)
                || "SANDBOX_PRUNE_HIDDEN".equals(purpose)
                || "SANDBOX_PRUNE_LIVE_DROPPED".equals(purpose)
                || "SANDBOX_PRUNE_LIVE_ARCHIVED".equals(purpose);
    }

    @Override
    public boolean enqueueSandboxPruningNotice(String tenantId, String purpose, String payload, Instant now) {
        if (tenantId == null || tenantId.isBlank() || !isSandboxPruningPurpose(purpose)) {
            return false;
        }
        String normalizedTenant = tenantId.strip();
        Instant effectiveNow = now == null ? Instant.now() : now;
        String pendingCondition = "SANDBOX_PRUNE_HIDDEN".equals(purpose) ? "" : "AND l.pending_delete_at IS NULL ";
        return transaction(connection -> {
            String email;
            String language;
            try (var query = statement(connection,
                    "SELECT u.email, COALESCE(u.account_language, 'en') FROM public.tenant_locations l JOIN public.users u ON u.username = l.owner_username WHERE l.tenant_id = ? "
                            + pendingCondition + "AND u.active = TRUE AND u.email IS NOT NULL AND u.email_verified_at IS NOT NULL",
                    normalizedTenant); var row = query.executeQuery()) {
                if (!row.next()) {
                    return false;
                }
                email = row.getString(1);
                language = row.getString(2);
            }
            try (var query = statement(connection,
                    "SELECT id FROM public.account_email_outbox WHERE subject_type = 'LOCATION' AND subject_id = ? AND purpose = ? AND state IN ('PENDING', 'CLAIMED')",
                    normalizedTenant, purpose); var row = query.executeQuery()) {
                if (row.next()) {
                    return false;
                }
            }
            long time = effectiveNow.toEpochMilli();
            update(connection,
                    "INSERT INTO public.account_email_outbox (id, purpose, subject_type, subject_id, tenant_id, language, recipient_email, payload, state, attempts, available_at, created_at) VALUES (?, ?, 'LOCATION', ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?)",
                    UUID.randomUUID().toString(), purpose, normalizedTenant, normalizedTenant, language, email, payload, time, time);
            return true;
        });
    }

    @Override
    public boolean enqueueVerifactuNotification(String tenantId, String purpose, Instant now) {
        if (tenantId == null || tenantId.isBlank() || !isVerifactuPurpose(purpose)) {
            return false;
        }
        String normalizedTenant = tenantId.strip();
        Instant effectiveNow = now == null ? Instant.now() : now;
        boolean onHold = "VERIFACTU_ON_HOLD".equals(purpose);
        return transaction(connection -> {
            String ownerUsername;
            boolean alreadyNotified;
            boolean wasOnHold;
            try (var query = statement(connection,
                    "SELECT owner_username, verifactu_hold_notified_at, verifactu_opened_notified_at FROM public.tenant_locations WHERE tenant_id = ? FOR UPDATE",
                    normalizedTenant); var row = query.executeQuery()) {
                if (!row.next()) {
                    return false;
                }
                ownerUsername = row.getString(1);
                wasOnHold = row.getTimestamp(2) != null;
                boolean wasOpened = row.getTimestamp(3) != null;
                alreadyNotified = onHold ? wasOnHold : wasOpened;
            }
            if (alreadyNotified) {
                return false;
            }
            try (var query = statement(connection,
                    "SELECT closed_at FROM public.tenant_billing WHERE tenant_id = ?",
                    normalizedTenant); var row = query.executeQuery()) {
                if (row.next() && row.getTimestamp(1) != null) {
                    return false;
                }
            }
            String email;
            String language;
            try (var query = statement(connection,
                    "SELECT email, COALESCE(account_language, 'en') FROM public.users WHERE username = ? AND active = TRUE AND email IS NOT NULL AND email_verified_at IS NOT NULL",
                    ownerUsername); var row = query.executeQuery()) {
                if (!row.next()) {
                    return false;
                }
                email = row.getString(1);
                language = row.getString(2);
            }
            String effectivePurpose = (!onHold && wasOnHold) ? "VERIFACTU_REOPENED" : purpose;
            if (onHold) {
                update(connection,
                        "UPDATE public.tenant_locations SET verifactu_hold_notified_at = ?, verifactu_opened_notified_at = NULL WHERE tenant_id = ?",
                        Timestamp.from(effectiveNow), normalizedTenant);
            } else {
                update(connection,
                        "UPDATE public.tenant_locations SET verifactu_opened_notified_at = ?, verifactu_hold_notified_at = NULL WHERE tenant_id = ?",
                        Timestamp.from(effectiveNow), normalizedTenant);
            }
            long time = effectiveNow.toEpochMilli();
            update(connection,
                    "INSERT INTO public.account_email_outbox (id, purpose, subject_type, subject_id, tenant_id, language, recipient_email, state, attempts, available_at, created_at) VALUES (?, ?, 'LOCATION', ?, ?, ?, ?, 'PENDING', 0, ?, ?)",
                    UUID.randomUUID().toString(), effectivePurpose, normalizedTenant, normalizedTenant, language, email, time, time);
            return true;
        });
    }
    private static PreparedStatement statement(Connection connection, String sql, Object... args) throws SQLException {
        var statement = connection.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
        return statement;
    }
    private static int update(Connection connection, String sql, Object... args) throws SQLException {
        try (var statement = statement(connection, sql, args)) { return statement.executeUpdate(); }
    }
    private <T> T transaction(Work<T> work) {
        try (var connection = source.getConnection()) {
            boolean original = connection.getAutoCommit(); connection.setAutoCommit(false);
            try { T result = work.run(connection); connection.commit(); return result; }
            catch (RuntimeException | SQLException error) { connection.rollback(); throw new IllegalStateException("Account email operation failed"); }
            finally { connection.setAutoCommit(original); }
        } catch (SQLException error) { throw new IllegalStateException("Account email database unavailable"); }
    }
    @FunctionalInterface private interface Work<T> { T run(Connection connection) throws SQLException; }
}
