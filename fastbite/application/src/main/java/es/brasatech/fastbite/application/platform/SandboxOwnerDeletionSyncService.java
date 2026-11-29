package es.brasatech.fastbite.application.platform;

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
 * Propagates owner-account deletion lifecycle actions (HIDE, UNDO, ERASE) from production to a
 * linked sandbox over the signed link.
 * <p>
 * Every live dispatch goes through the durable queue with a database-generated monotonic sequence
 * number and a unique {@code claimToken} so concurrent updates (e.g. HIDE -> UNDO) are never lost
 * and stale messages cannot overwrite newer state on the sandbox.
 */
@Service
public class SandboxOwnerDeletionSyncService {

    private static final Logger log = LoggerFactory.getLogger(SandboxOwnerDeletionSyncService.class);
    private static final int BATCH_LIMIT = 20;
    private static final Duration CLAIM_LEASE = Duration.ofMinutes(15);

    private final PlatformEnvironment environment;
    private final PlatformLink link;
    private final SandboxLinkPort sandboxLink;
    private final PendingSandboxOwnerDeletionPort pendingPort;
    private final Clock clock;

    @Autowired
    public SandboxOwnerDeletionSyncService(
            PlatformEnvironment environment,
            @Autowired(required = false) PlatformLink link,
            @Autowired(required = false) SandboxLinkPort sandboxLink,
            @Autowired(required = false) PendingSandboxOwnerDeletionPort pendingPort,
            @Autowired(required = false) Clock clock) {
        this.environment = Objects.requireNonNull(environment, "environment");
        this.link = link;
        this.sandboxLink = sandboxLink;
        this.pendingPort = pendingPort;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public boolean active() {
        return environment.production() && link != null && link.linked() && sandboxLink != null;
    }

    public boolean propagate(String ownerUsername, PendingSandboxOwnerDeletionPort.Action action, Instant eraseAfter) {
        if (!active() || ownerUsername == null || ownerUsername.isBlank() || action == null) {
            return true;
        }
        String cleanOwner = ownerUsername.strip();
        Instant now = clock.instant();
        if (pendingPort == null) {
            try {
                sandboxLink.propagateOwnerDeletion(cleanOwner, action, eraseAfter, 0L);
                return true;
            } catch (RuntimeException e) {
                log.warn("Could not propagate owner deletion {} for {} to sandbox: {}",
                        action, cleanOwner, e.getMessage());
                return false;
            }
        }
        // Always route through the queue + DB-assigned seq + claim token so concurrent updates are never lost.
        long storedSeq = pendingPort.enqueue(cleanOwner, action, eraseAfter, null, now, now);
        String claimToken = UUID.randomUUID().toString();
        if (!pendingPort.claim(cleanOwner, claimToken, now, now.minus(CLAIM_LEASE))) {
            return false;
        }
        try {
            sandboxLink.propagateOwnerDeletion(cleanOwner, action, eraseAfter, storedSeq);
            pendingPort.markDone(cleanOwner, claimToken);
            return true;
        } catch (RuntimeException e) {
            log.warn("Could not propagate owner deletion {} for {} to sandbox yet: {}",
                    action, cleanOwner, e.getMessage());
            Instant attemptNow = clock.instant();
            pendingPort.reschedule(cleanOwner, claimToken, 1, attemptNow.plusSeconds(30), e.getMessage(), attemptNow);
            return false;
        }
    }

    public int retryDue(Instant deadline) {
        if (!active() || pendingPort == null) {
            return 0;
        }
        Instant now = clock.instant();
        List<PendingSandboxOwnerDeletionPort.PendingOwnerSync> due = pendingPort.due(now, BATCH_LIMIT);
        int delivered = 0;
        for (PendingSandboxOwnerDeletionPort.PendingOwnerSync item : due) {
            if (deadline != null && !clock.instant().isBefore(deadline)) {
                break;
            }
            Instant claimNow = clock.instant();
            String claimToken = UUID.randomUUID().toString();
            if (!pendingPort.claim(item.ownerUsername(), claimToken, claimNow, claimNow.minus(CLAIM_LEASE))) {
                continue;
            }
            try {
                sandboxLink.propagateOwnerDeletion(item.ownerUsername(), item.action(), item.eraseAfter(), item.seq());
                pendingPort.markDone(item.ownerUsername(), claimToken);
                delivered++;
            } catch (RuntimeException e) {
                int nextAttempts = item.attempts() + 1;
                Instant attemptNow = clock.instant();
                pendingPort.reschedule(
                        item.ownerUsername(),
                        claimToken,
                        nextAttempts,
                        attemptNow.plus(backoff(nextAttempts)),
                        e.getMessage(),
                        attemptNow);
            }
        }
        return delivered;
    }

    static Duration backoff(int attempts) {
        long minutes = Math.min(60L, 1L << Math.min(attempts, 6));
        return Duration.ofMinutes(minutes);
    }
}
