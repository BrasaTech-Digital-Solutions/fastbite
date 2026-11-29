package es.brasatech.fastbite.application.mail;

import java.time.Instant;
import java.util.Optional;

/** Short database operations; implementations must not perform SMTP. */
public interface AccountMailOutboxPort {
    record Cleanup(int tokens, int limits, int outbox) { }
    Cleanup cleanup(Instant now);
    record Claim(String id, String claimId, String subjectId, int attempts, String purpose, String payload) {
        public Claim(String id, String claimId, String subjectId, int attempts, String purpose) {
            this(id, claimId, subjectId, attempts, purpose, null);
        }
        public Claim(String id, String claimId, String subjectId, int attempts) {
            this(id, claimId, subjectId, attempts, "OWNER_SETUP", null);
        }
    }
    record Recipient(String email, String username, String language) { }
    Optional<Claim> claim(Instant now);
    Optional<Claim> claimForSubject(String subjectId, Instant now);
    Optional<Recipient> issue(Claim claim, String hash, Instant now);
    default Optional<Recipient> issueOwnerSetup(Claim claim, String hash, Instant now) { return issue(claim, hash, now); }
    void sent(Claim claim, Instant now);
    String failed(Claim claim, Instant now);
    /**
     * Enqueues a VERI*FACTU state-transition email ({@code VERIFACTU_ON_HOLD} or
     * {@code VERIFACTU_OPENED}) once per transition for the given production location.
     *
     * @return {@code true} when a new outbox row was queued
     */
    default boolean enqueueVerifactuNotification(String tenantId, String purpose, Instant now) {
        return false;
    }
    /**
     * Claims the next pending sandbox-pruning notice from the outbox.
     */
    default Optional<Claim> claimSandboxPruning(Instant now) {
        return Optional.empty();
    }
    /**
     * Enqueues a sandbox-pruning service notice ({@code SANDBOX_PRUNE_*}) for a sandbox location.
     *
     * @return {@code true} when a new outbox row was queued
     */
    default boolean enqueueSandboxPruningNotice(String tenantId, String purpose, Instant now) {
        return enqueueSandboxPruningNotice(tenantId, purpose, null, now);
    }
    default boolean enqueueSandboxPruningNotice(String tenantId, String purpose, String payload, Instant now) {
        return false;
    }
    /**
     * Stamps a free-trial reminder ({@code TRIAL_REMINDER_7D} or {@code TRIAL_REMINDER_1D}) on the
     * location's billing row and queues its email in the same transaction, so every instance agrees on
     * one reminder per trial end. A reminder stamped for an earlier trial end (the trial was extended)
     * is due again.
     *
     * @return {@code true} when a new outbox row was queued
     */
    default boolean enqueueTrialReminder(String tenantId, String purpose, Instant trialEndsAt, String payload, Instant now) {
        return false;
    }
}
