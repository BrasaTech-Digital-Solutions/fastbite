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

/**
 * Propagates owner-account deletion lifecycle actions (HIDE, UNDO, ERASE) from production to a
 * linked sandbox over the signed link, queuing retries in {@link PendingSandboxOwnerDeletionPort}
 * if the sandbox cannot be reached immediately.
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
        try {
            sandboxLink.propagateOwnerDeletion(cleanOwner, action, eraseAfter);
            if (pendingPort != null) {
                pendingPort.markDone(cleanOwner);
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("Could not propagate owner deletion {} for {} to sandbox yet: {}",
                    action, cleanOwner, e.getMessage());
            if (pendingPort != null) {
                pendingPort.enqueue(cleanOwner, action, eraseAfter, e.getMessage(), now, now.plusSeconds(30));
            }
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
            if (!pendingPort.claim(item.ownerUsername(), claimNow, claimNow.minus(CLAIM_LEASE))) {
                continue;
            }
            try {
                sandboxLink.propagateOwnerDeletion(item.ownerUsername(), item.action(), item.eraseAfter());
                pendingPort.markDone(item.ownerUsername());
                delivered++;
            } catch (RuntimeException e) {
                int nextAttempts = item.attempts() + 1;
                Instant attemptNow = clock.instant();
                pendingPort.reschedule(
                        item.ownerUsername(),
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
