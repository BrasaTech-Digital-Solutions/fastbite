package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.platform.AdminAuditPort;
import es.brasatech.fastbite.application.platform.PendingSandboxDeletionPort;
import es.brasatech.fastbite.application.platform.PendingSandboxExceptionSyncPort;
import es.brasatech.fastbite.application.platform.PendingSandboxOwnerDeletionPort;
import es.brasatech.fastbite.application.platform.PendingSandboxSessionInvalidationPort;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxProvisioningPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Exposes retry-queue backlogs and admin-triggered "Reintentar ahora" execution inside the normal
 * job time budget ({@link VerifactuSubmissionJob#TIME_BUDGET}), with full audit logging.
 */
@Service
public class AdminQueueService {

    public static final String QUEUE_DELETION = "deletion";
    public static final String QUEUE_PROVISIONING = "provisioning";
    public static final String QUEUE_EXCEPTION = "exception";
    public static final String QUEUE_SESSION_INVALIDATION = "session-invalidation";
    public static final String QUEUE_OWNER_DELETION = "owner-deletion";

    public record QueueStatus(
            String id,
            String labelKey,
            long backlog,
            boolean active) {
    }

    public record RetryOutcome(
            String queueId,
            long beforeBacklog,
            long afterBacklog) {
    }

    private final PlatformLink link;
    private final PendingSandboxDeletionPort deletionPort;
    private final SandboxProvisioningPort provisioningPort;
    private final PendingSandboxExceptionSyncPort exceptionPort;
    private final PendingSandboxSessionInvalidationPort sessionPort;
    private final PendingSandboxOwnerDeletionPort ownerDeletionPort;
    private final SandboxDeletionSyncJob deletionJob;
    private final SandboxProvisioningJob provisioningJob;
    private final SandboxExceptionSyncJob exceptionJob;
    private final SandboxSessionInvalidationJob sessionJob;
    private final SandboxOwnerDeletionSyncJob ownerDeletionJob;
    private final AdminAuditPort auditPort;
    private final Clock clock;

    @Autowired
    public AdminQueueService(
            @Autowired(required = false) PlatformLink link,
            @Autowired(required = false) PendingSandboxDeletionPort deletionPort,
            @Autowired(required = false) SandboxProvisioningPort provisioningPort,
            @Autowired(required = false) PendingSandboxExceptionSyncPort exceptionPort,
            @Autowired(required = false) PendingSandboxSessionInvalidationPort sessionPort,
            @Autowired(required = false) PendingSandboxOwnerDeletionPort ownerDeletionPort,
            @Autowired(required = false) SandboxDeletionSyncJob deletionJob,
            @Autowired(required = false) SandboxProvisioningJob provisioningJob,
            @Autowired(required = false) SandboxExceptionSyncJob exceptionJob,
            @Autowired(required = false) SandboxSessionInvalidationJob sessionJob,
            @Autowired(required = false) SandboxOwnerDeletionSyncJob ownerDeletionJob,
            @Autowired(required = false) AdminAuditPort auditPort,
            @Autowired(required = false) Clock clock) {
        this.link = link;
        this.deletionPort = deletionPort;
        this.provisioningPort = provisioningPort;
        this.exceptionPort = exceptionPort;
        this.sessionPort = sessionPort;
        this.ownerDeletionPort = ownerDeletionPort;
        this.deletionJob = deletionJob;
        this.provisioningJob = provisioningJob;
        this.exceptionJob = exceptionJob;
        this.sessionJob = sessionJob;
        this.ownerDeletionJob = ownerDeletionJob;
        this.auditPort = auditPort;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public List<QueueStatus> listQueues() {
        boolean linkedProd = link != null && link.linkedProduction();
        if (!linkedProd) {
            return List.of();
        }
        List<QueueStatus> queues = new ArrayList<>();
        queues.add(new QueueStatus(QUEUE_DELETION, "admin.jobs.queue.deletion",
                deletionPort == null ? 0L : deletionPort.countPending(), deletionJob != null));
        queues.add(new QueueStatus(QUEUE_PROVISIONING, "admin.jobs.queue.provisioning",
                provisioningPort == null ? 0L : provisioningPort.countPending(), provisioningJob != null));
        queues.add(new QueueStatus(QUEUE_EXCEPTION, "admin.jobs.queue.exception",
                exceptionPort == null ? 0L : exceptionPort.countPending(), exceptionJob != null));
        queues.add(new QueueStatus(QUEUE_SESSION_INVALIDATION, "admin.jobs.queue.session",
                sessionPort == null ? 0L : sessionPort.countPending(), sessionJob != null));
        queues.add(new QueueStatus(QUEUE_OWNER_DELETION, "admin.jobs.queue.owner_deletion",
                ownerDeletionPort == null ? 0L : ownerDeletionPort.countPending(), ownerDeletionJob != null));
        return queues;
    }

    public long totalBacklog() {
        return listQueues().stream().mapToLong(QueueStatus::backlog).sum();
    }

    public RetryOutcome retryNow(String queueId, String adminUsername) {
        if (queueId == null || queueId.isBlank()) {
            throw new IllegalArgumentException("Queue id is required.");
        }
        Instant now = clock.instant();
        Instant deadline = now.plus(VerifactuSubmissionJob.TIME_BUDGET);
        String cleanId = queueId.strip();
        long before = backlogFor(cleanId);
        long after = before;
        String errorMessage = null;
        try {
            switch (cleanId) {
                case QUEUE_DELETION -> {
                    if (deletionJob != null) deletionJob.run(deadline);
                }
                case QUEUE_PROVISIONING -> {
                    if (provisioningJob != null) provisioningJob.run(deadline);
                }
                case QUEUE_EXCEPTION -> {
                    if (exceptionJob != null) exceptionJob.run(deadline);
                }
                case QUEUE_SESSION_INVALIDATION -> {
                    if (sessionJob != null) sessionJob.run(deadline);
                }
                case QUEUE_OWNER_DELETION -> {
                    if (ownerDeletionJob != null) ownerDeletionJob.run(deadline);
                }
                default -> throw new IllegalArgumentException("Unknown queue: " + queueId);
            }
            after = backlogFor(cleanId);
            return new RetryOutcome(cleanId, before, after);
        } catch (RuntimeException e) {
            errorMessage = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            after = safeBacklogFor(cleanId, before);
            throw e;
        } finally {
            if (auditPort != null && isKnownQueue(cleanId)) {
                String summaryNew = errorMessage == null
                        ? "backlog=" + after
                        : "backlog=" + after + " (ERROR: " + errorMessage + ")";
                auditPort.record(
                        adminUsername,
                        "RETRY_QUEUE_TRIGGER",
                        null,
                        cleanId,
                        "backlog=" + before,
                        summaryNew,
                        "Manual retry from /owner/platform/jobs",
                        clock.instant());
            }
        }
    }

    private boolean isKnownQueue(String cleanId) {
        return switch (cleanId) {
            case QUEUE_DELETION, QUEUE_PROVISIONING, QUEUE_EXCEPTION, QUEUE_SESSION_INVALIDATION, QUEUE_OWNER_DELETION -> true;
            default -> false;
        };
    }

    private long backlogFor(String cleanId) {
        return switch (cleanId) {
            case QUEUE_DELETION -> deletionPort == null ? 0L : deletionPort.countPending();
            case QUEUE_PROVISIONING -> provisioningPort == null ? 0L : provisioningPort.countPending();
            case QUEUE_EXCEPTION -> exceptionPort == null ? 0L : exceptionPort.countPending();
            case QUEUE_SESSION_INVALIDATION -> sessionPort == null ? 0L : sessionPort.countPending();
            case QUEUE_OWNER_DELETION -> ownerDeletionPort == null ? 0L : ownerDeletionPort.countPending();
            default -> throw new IllegalArgumentException("Unknown queue: " + cleanId);
        };
    }

    private long safeBacklogFor(String cleanId, long fallback) {
        try {
            return backlogFor(cleanId);
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }
}
