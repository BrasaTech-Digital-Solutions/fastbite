package es.brasatech.fastbite.application.platform;

import es.brasatech.fastbite.application.tenant.AdminExceptionStore;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Mirrors production OWNER and LOCATION admin exceptions (create and remove) to a linked sandbox
 * over the signed link. Production -> sandbox only; sandbox never writes to production.
 * Retries via {@link PendingSandboxExceptionSyncPort} if the sandbox is temporarily unreachable.
 */
@Service
public class SandboxExceptionSyncService {

    private static final Logger log = LoggerFactory.getLogger(SandboxExceptionSyncService.class);

    static final Duration FIRST_RETRY = Duration.ofSeconds(30);
    static final Duration LONGEST_WAIT = Duration.ofMinutes(30);
    static final Duration CLAIM_LEASE = Duration.ofMinutes(15);
    private static final int BATCH_SIZE = 20;

    private final PlatformLink link;
    private final SandboxLinkPort sandboxLink;
    private final PendingSandboxExceptionSyncPort pending;
    private final AdminExceptionStore store;
    private final SandboxProvisioningPort provisioningQueue;
    private final Clock clock;

    @Autowired
    public SandboxExceptionSyncService(
            PlatformLink link,
            SandboxLinkPort sandboxLink,
            PendingSandboxExceptionSyncPort pending,
            AdminExceptionStore store,
            @Autowired(required = false) SandboxProvisioningPort provisioningQueue,
            Clock clock) {
        this.link = Objects.requireNonNull(link, "link");
        this.sandboxLink = Objects.requireNonNull(sandboxLink, "sandboxLink");
        this.pending = Objects.requireNonNull(pending, "pending");
        this.store = Objects.requireNonNull(store, "store");
        this.provisioningQueue = provisioningQueue;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public SandboxExceptionSyncService(
            PlatformLink link,
            SandboxLinkPort sandboxLink,
            PendingSandboxExceptionSyncPort pending,
            AdminExceptionStore store,
            Clock clock) {
        this(link, sandboxLink, pending, store, null, clock);
    }

    public boolean mirrorCreateNowOrEnqueue(AdminException exception) {
        if (!link.linkedProduction() || exception == null || exception.type().isAuditOnly()) {
            return false;
        }
        if (exception.targetType() != AdminExceptionTargetType.OWNER
                && exception.targetType() != AdminExceptionTargetType.LOCATION) {
            return false;
        }
        Instant now = clock.instant();
        try {
            sandboxLink.mirrorExceptionCreate(exception);
            pending.markDone(exception.id());
            log.info("Mirrored admin exception {} ({} {}:{}) to linked sandbox",
                    exception.id(), exception.type(), exception.targetType(), exception.targetId());
            return true;
        } catch (RuntimeException e) {
            if (shouldDropAbsentLocation(exception, e)) {
                pending.markDone(exception.id());
                log.info("Not retrying mirrored LOCATION exception {} for absent sandbox location {} (provisioning not pending)",
                        exception.id(), exception.targetId());
                return false;
            }
            log.warn("Could not mirror admin exception {} to sandbox immediately; queued for retry: {}",
                    exception.id(), e.getMessage());
            pending.enqueue(exception.id(), PendingSandboxExceptionSyncPort.Action.UPSERT,
                    e.getMessage(), now, now.plus(FIRST_RETRY));
            return false;
        }
    }

    public boolean mirrorRemoveNowOrEnqueue(AdminException removed) {
        if (!link.linkedProduction() || removed == null || removed.type().isAuditOnly()) {
            return false;
        }
        if (removed.targetType() != AdminExceptionTargetType.OWNER
                && removed.targetType() != AdminExceptionTargetType.LOCATION) {
            return false;
        }
        Instant now = clock.instant();
        Instant removedAt = removed.removedAt() != null ? removed.removedAt() : now;
        String removedBy = removed.removedBy() != null ? removed.removedBy() : removed.createdBy();
        try {
            sandboxLink.mirrorExceptionRemove(removed.id(), removedBy, removedAt);
            pending.markDone(removed.id());
            log.info("Mirrored removal of admin exception {} to linked sandbox", removed.id());
            return true;
        } catch (RuntimeException e) {
            log.warn("Could not mirror removal of admin exception {} to sandbox immediately; queued for retry: {}",
                    removed.id(), e.getMessage());
            pending.enqueue(removed.id(), PendingSandboxExceptionSyncPort.Action.REMOVE,
                    e.getMessage(), now, now.plus(FIRST_RETRY));
            return false;
        }
    }

    public int sendDue() {
        return sendDue(null);
    }

    public int sendDue(Instant deadline) {
        if (!link.linkedProduction()) {
            return 0;
        }
        Instant now = clock.instant();
        if (deadline != null && !now.isBefore(deadline)) {
            return 0;
        }
        List<PendingSandboxExceptionSyncPort.PendingSync> due = pending.due(now, BATCH_SIZE);
        int completed = 0;
        for (PendingSandboxExceptionSyncPort.PendingSync item : due) {
            if (deadline != null && !clock.instant().isBefore(deadline)) {
                break;
            }
            UUID id = item.exceptionId();
            if (!pending.claim(id, now, now.minus(CLAIM_LEASE))) {
                continue;
            }
            AdminException exception = store.findById(id).orElse(null);
            if (exception == null) {
                pending.markDone(id);
                continue;
            }
            try {
                if (item.action() == PendingSandboxExceptionSyncPort.Action.REMOVE || exception.removedAt() != null) {
                    Instant removedAt = exception.removedAt() != null ? exception.removedAt() : now;
                    String removedBy = exception.removedBy() != null ? exception.removedBy() : exception.createdBy();
                    sandboxLink.mirrorExceptionRemove(id, removedBy, removedAt);
                } else {
                    sandboxLink.mirrorExceptionCreate(exception);
                }
                pending.markDone(id);
                completed++;
                log.info("Retry succeeded: sandbox {} for admin exception {}", item.action(), id);
            } catch (RuntimeException e) {
                if (shouldDropAbsentLocation(exception, e)) {
                    pending.markDone(id);
                    log.info("Stopped retrying mirrored LOCATION exception {} for absent sandbox location {} (provisioning not pending)",
                            id, exception.targetId());
                    continue;
                }
                int nextAttempts = item.attempts() + 1;
                Instant nextAt = now.plus(backoff(item.attempts()));
                pending.reschedule(id, nextAttempts, nextAt, e.getMessage(), now);
                log.warn("Retry {} failed for sandbox {} of admin exception {}; next attempt at {}: {}",
                        nextAttempts, item.action(), id, nextAt, e.getMessage());
            }
        }
        return completed;
    }

    private boolean shouldDropAbsentLocation(AdminException exception, RuntimeException error) {
        if (exception == null || exception.targetType() != AdminExceptionTargetType.LOCATION) {
            return false;
        }
        if (!(error instanceof SandboxLinkPort.Unavailable u)
                || u.reason() != SandboxLinkPort.Reason.LOCATION_ABSENT) {
            return false;
        }
        return provisioningQueue == null
                || provisioningQueue.find(exception.targetId())
                        .filter(e -> e.state() == SandboxProvisioningPort.State.PENDING)
                        .isEmpty();
    }

    static Duration backoff(int attemptsBefore) {
        int shift = Math.min(Math.max(attemptsBefore, 0), 10);
        Duration wait = FIRST_RETRY.multipliedBy(1L << shift);
        return wait.compareTo(LONGEST_WAIT) > 0 ? LONGEST_WAIT : wait;
    }
}
