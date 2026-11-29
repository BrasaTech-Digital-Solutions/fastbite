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
 * Signs an owner out of the linked sandbox when their password is changed or reset in production (J61).
 * Idempotent, backed by {@link PendingSandboxSessionInvalidationPort}, and a no-op in standalone or sandbox.
 */
@Service
public class SandboxSessionInvalidationService {

    private static final Logger log = LoggerFactory.getLogger(SandboxSessionInvalidationService.class);

    static final Duration FIRST_RETRY = Duration.ofSeconds(30);
    static final Duration LONGEST_WAIT = Duration.ofMinutes(30);
    static final Duration CLAIM_LEASE = Duration.ofMinutes(15);
    private static final int BATCH_SIZE = 20;

    private final PlatformLink link;
    private final SandboxLinkPort sandboxLink;
    private final PendingSandboxSessionInvalidationPort pending;
    private final Clock clock;

    @Autowired
    public SandboxSessionInvalidationService(
            PlatformLink link,
            SandboxLinkPort sandboxLink,
            PendingSandboxSessionInvalidationPort pending,
            Clock clock) {
        this.link = Objects.requireNonNull(link, "link");
        this.sandboxLink = Objects.requireNonNull(sandboxLink, "sandboxLink");
        this.pending = Objects.requireNonNull(pending, "pending");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public boolean invalidateNowOrEnqueue(String ownerUsername) {
        if (!link.linkedProduction() || ownerUsername == null || ownerUsername.isBlank()) {
            return false;
        }
        String cleanOwner = ownerUsername.strip();
        Instant now = clock.instant();
        try {
            sandboxLink.invalidateSandboxOwnerSessions(cleanOwner);
            pending.markDone(cleanOwner);
            log.info("Invalidated sandbox sessions for owner '{}'", cleanOwner);
            return true;
        } catch (RuntimeException e) {
            log.warn("Could not invalidate sandbox sessions for owner '{}' immediately; queued for retry: {}",
                    cleanOwner, e.getMessage());
            pending.enqueue(cleanOwner, e.getMessage(), now, now.plus(FIRST_RETRY));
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
        List<PendingSandboxSessionInvalidationPort.PendingInvalidation> due = pending.due(now, BATCH_SIZE);
        int completed = 0;
        for (PendingSandboxSessionInvalidationPort.PendingInvalidation item : due) {
            if (deadline != null && !clock.instant().isBefore(deadline)) {
                break;
            }
            String owner = item.ownerUsername();
            if (!pending.claim(owner, now, now.minus(CLAIM_LEASE))) {
                continue;
            }
            try {
                sandboxLink.invalidateSandboxOwnerSessions(owner);
                pending.markDone(owner);
                completed++;
                log.info("Retry succeeded: invalidated sandbox sessions for owner '{}'", owner);
            } catch (RuntimeException e) {
                int nextAttempts = item.attempts() + 1;
                Instant nextAt = now.plus(backoff(item.attempts()));
                pending.reschedule(owner, nextAttempts, nextAt, e.getMessage(), now);
                log.warn("Retry {} failed for sandbox session invalidation of owner '{}'; next attempt at {}: {}",
                        nextAttempts, owner, nextAt, e.getMessage());
            }
        }
        return completed;
    }

    static Duration backoff(int attemptsBefore) {
        int shift = Math.min(Math.max(attemptsBefore, 0), 10);
        Duration wait = FIRST_RETRY.multipliedBy(1L << shift);
        return wait.compareTo(LONGEST_WAIT) > 0 ? LONGEST_WAIT : wait;
    }
}
