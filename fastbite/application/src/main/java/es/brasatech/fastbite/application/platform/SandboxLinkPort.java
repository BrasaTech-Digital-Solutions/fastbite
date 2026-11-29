package es.brasatech.fastbite.application.platform;

import es.brasatech.fastbite.domain.tenant.AdminException;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Production's calls to its sandbox. */
public interface SandboxLinkPort {

    /** Default bundle size limit (200 MiB). */
    long DEFAULT_MAX_BUNDLE_BYTES = 200L * 1024 * 1024;

    /**
     * A location as production sets it up in the sandbox: its owner and the location itself.
     *
     * @param ownerName the owner's full name, shown in the sandbox
     */
    record LinkedLocation(
            String tenantId,
            String ownerUsername,
            String ownerName,
            String plan,
            String ownerEmail,
            Instant ownerEmailVerifiedAt,
            String ownerLanguage) {
        public LinkedLocation(String tenantId, String ownerUsername, String ownerName, String plan) {
            this(tenantId, ownerUsername, ownerName, plan, null, null, null);
        }
    }

    /**
     * Read-only status of a location on production, queried by a linked sandbox before deletion or pruning.
     */
    record ProductionLocationStatus(
            boolean exists,
            boolean closed,
            boolean hasFiscalOrPaidActivity,
            boolean hasOrdersInProgress,
            boolean pendingDelete,
            Instant eraseAfter,
            boolean legalHold,
            boolean pruningExempt) {
        public ProductionLocationStatus(
                boolean exists,
                boolean closed,
                boolean hasFiscalOrPaidActivity,
                boolean hasOrdersInProgress,
                boolean pendingDelete,
                Instant eraseAfter) {
            this(exists, closed, hasFiscalOrPaidActivity, hasOrdersInProgress, pendingDelete, eraseAfter, false, false);
        }

        public ProductionLocationStatus(
                boolean exists,
                boolean closed,
                boolean hasFiscalOrPaidActivity,
                boolean hasOrdersInProgress) {
            this(exists, closed, hasFiscalOrPaidActivity, hasOrdersInProgress, false, null, false, false);
        }

        public static final ProductionLocationStatus ABSENT =
                new ProductionLocationStatus(false, false, false, false, false, null, false, false);
    }

    enum Reason { UNREACHABLE, OTHER_VERSION, NOTHING_TO_PROMOTE, TOO_LARGE, TIMED_OUT, REFUSED, LOCATION_ABSENT }

    /** The sandbox could not take it now: it is down, on another version during a release, or refused it. */
    class Unavailable extends RuntimeException {
        private final Reason reason;

        public Unavailable(String message) {
            this(Reason.UNREACHABLE, message);
        }

        public Unavailable(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }

        public Unavailable(Reason reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    /** Thrown when streaming a bundle fails during read due to timeout, size limit or other stream errors. */
    class BundleStreamException extends IOException {
        private final Reason reason;

        public BundleStreamException(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }

        public BundleStreamException(Reason reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    /** Sets the location up in the sandbox; doing it again changes nothing. */
    void provision(LinkedLocation location);

    /**
     * Streams the sandbox location's production bundle.
     * The returned InputStream is bounded by maxBytes and protected by a watchdog deadline;
     * the caller must close it.
     */
    InputStream streamBundle(String tenantId, String ownerUsername, long maxBytes);

    /**
     * Streams the sandbox location's production bundle using the default 200 MiB limit.
     */
    default InputStream streamBundle(String tenantId, String ownerUsername) {
        return streamBundle(tenantId, ownerUsername, DEFAULT_MAX_BUNDLE_BYTES);
    }

    /**
     * Queries production's read-only location status from a linked sandbox.
     * Throws {@link Unavailable} if production cannot be reached or refuses the call.
     */
    default ProductionLocationStatus fetchProductionLocationStatus(String tenantId, String ownerUsername) {
        throw new Unavailable(Reason.UNREACHABLE, "Production status check is not supported");
    }

    /**
     * Strict read-only check used by sandbox pruning: uses a short timeout (3 s) and treats ONLY
     * HTTP 200 with {@code exists=false} as absent. HTTP 404 or any non-200 status throws
     * {@link Unavailable} so misconfigured/unreachable production never causes pruning.
     */
    default ProductionLocationStatus fetchProductionLocationStatusForPruning(String tenantId, String ownerUsername) {
        return fetchProductionLocationStatus(tenantId, ownerUsername);
    }

    /**
     * Tells a linked sandbox to delete its copy of a location after production deleted or closed it.
     * Idempotent: an already-deleted sandbox copy succeeds.
     */
    default void deleteSandboxLocation(String tenantId, String ownerUsername) {
        throw new Unavailable(Reason.UNREACHABLE, "Sandbox deletion over link is not supported");
    }

    /**
     * Tells a linked sandbox to hide its copy of a location during the production undo window.
     * Idempotent: an already-hidden or absent sandbox copy succeeds.
     */
    default void hideSandboxLocation(String tenantId, String ownerUsername, Instant eraseAfter) {
        throw new Unavailable(Reason.UNREACHABLE, "Sandbox hide over link is not supported");
    }

    /**
     * Tells a linked sandbox to restore its hidden copy of a location after production undid deletion.
     * Idempotent: an already-active or absent sandbox copy succeeds.
     */
    default void restoreSandboxLocation(String tenantId, String ownerUsername) {
        throw new Unavailable(Reason.UNREACHABLE, "Sandbox restore over link is not supported");
    }

    /**
     * Restores the hidden sandbox copy and reports whether the location existed on sandbox ({@code true})
     * or was already absent ({@code false}, so production should re-provision it).
     */
    default boolean restoreSandboxLocationAndReportPresence(String tenantId, String ownerUsername) {
        restoreSandboxLocation(tenantId, ownerUsername);
        return true;
    }

    /**
     * Best-effort push of the owner's verified email, full name, and language from production to a linked sandbox
     * so sandbox pruning notices and contact fallbacks stay aligned.
     */
    default void syncOwnerProfile(
            String ownerUsername,
            String fullName,
            String email,
            Instant emailVerifiedAt,
            String language) {
        // Optional no-op by default for tests and unlinked environments.
    }

    /**
     * Mirrors a production admin exception (OWNER or shared LOCATION) to a linked sandbox.
     * Idempotent by exception UUID.
     */
    default void mirrorExceptionCreate(AdminException exception) {
        throw new Unavailable(Reason.UNREACHABLE, "Sandbox exception mirror over link is not supported");
    }

    /**
     * Mirrors the removal of a production admin exception to a linked sandbox.
     * Idempotent by exception UUID.
     */
    default void mirrorExceptionRemove(UUID exceptionId, String removedBy, Instant removedAt) {
        throw new Unavailable(Reason.UNREACHABLE, "Sandbox exception removal mirror over link is not supported");
    }

    /**
     * Streams production's current setup bundle to a linked sandbox so a dropped idle sandbox
     * can be rebuilt on next open.
     */
    default InputStream streamProductionSetupBundle(String tenantId, String ownerUsername, long maxBytes) {
        throw new Unavailable(Reason.UNREACHABLE, "Production setup bundle streaming over link is not supported");
    }

    /**
     * Lightweight read-only query asking production for its current setup bundle SHA-256 hash so
     * a clean sandbox entry can skip downloading and importing the ZIP when nothing changed.
     */
    default Optional<String> fetchProductionSetupBundleHash(String tenantId, String ownerUsername) {
        return Optional.empty();
    }

    /**
     * Best-effort / retried owner-level call telling the linked sandbox to sign out all active
     * sessions for the given owner after a production password change or reset (J61).
     */
    default void invalidateSandboxOwnerSessions(String ownerUsername) {
        throw new Unavailable(Reason.UNREACHABLE, "Sandbox owner session invalidation over link is not supported");
    }

    /**
     * Read-only status of a location on a linked sandbox, queried by production's admin console.
     */
    record SandboxLocationStatus(
            boolean exists,
            boolean hidden,
            boolean archived,
            String pruningStage,
            Instant lastActivityAt) {
        public static final SandboxLocationStatus ABSENT =
                new SandboxLocationStatus(false, false, false, null, null);
    }

    /**
     * Best-effort notification from production to a linked sandbox after a promotion is applied,
     * recording the promoted bundle's deterministic SHA-256 hash so sandbox pruning can distinguish
     * unchanged sandboxes (drop) from sandboxes with unpromoted edits (archive).
     */
    default void recordPromotionBundleHash(String tenantId, String ownerUsername, String bundleHash) {
        // Optional no-op by default for tests and unlinked environments.
    }

    /**
     * Read-only query from linked production to its sandbox for the admin location detail page.
     * Returns empty if the sandbox is unreachable or unavailable.
     */
    default Optional<SandboxLocationStatus> fetchSandboxLocationStatus(String tenantId, String ownerUsername) {
        return Optional.empty();
    }

    /**
     * Propagates an owner-account deletion lifecycle action (HIDE, UNDO, ERASE) from production to
     * its linked sandbox with a monotonic sequence number. Idempotent on the sandbox side.
     */
    default void propagateOwnerDeletion(
            String ownerUsername,
            PendingSandboxOwnerDeletionPort.Action action,
            Instant eraseAfter,
            long seq) {
        propagateOwnerDeletion(ownerUsername, action, eraseAfter);
    }

    /**
     * Propagates an owner-account deletion lifecycle action (HIDE, UNDO, ERASE) from production to
     * its linked sandbox. Idempotent on the sandbox side.
     */
    default void propagateOwnerDeletion(
            String ownerUsername,
            PendingSandboxOwnerDeletionPort.Action action,
            Instant eraseAfter) {
        throw new Unavailable(Reason.UNREACHABLE, "Sandbox owner deletion sync over link is not supported");
    }
}
