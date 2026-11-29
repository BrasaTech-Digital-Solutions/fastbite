package es.brasatech.fastbite.application.platform;

import es.brasatech.fastbite.application.tenant.AdminExceptionService;
import es.brasatech.fastbite.application.tenant.LocationLifecycleService;
import es.brasatech.fastbite.application.tenant.TenantDeletionPort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.domain.tenant.PendingOwnerDeletion;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Coordinates platform-admin owner account deletion (J59/J63).
 * <p>
 * Production decides:
 * <ul>
 *   <li>Refuses if ANY location owned by the owner has fiscal/paid activity or is already closed
 *       ("Cierra primero sus restaurantes").</li>
 *   <li>Refuses if the owner or ANY location has an active {@code LEGAL_HOLD}.</li>
 *   <li>All-or-nothing: hides every location through the existing lifecycle; if any subsequent
 *       location fails (e.g. orders in progress), restores all already-hidden locations and audits the rollback.</li>
 *   <li>Undo is conditional on {@code erase_after > now} and no active erase claim; erase atomically
 *       verifies the claim and deletes {@code public.users} in the same transaction.</li>
 * </ul>
 */
@Service
public class OwnerDeletionService {

    private static final Logger log = LoggerFactory.getLogger(OwnerDeletionService.class);
    private static final Duration ERASE_CLAIM_LEASE = Duration.ofMinutes(15);

    public record RequestResult(Outcome outcome, Instant eraseAfter, int hiddenLocations) {
        public RequestResult(Outcome outcome) {
            this(outcome, null, 0);
        }

        public enum Outcome {
            SCHEDULED,
            NOT_PRODUCTION,
            NOT_FOUND,
            PROTECTED_OWNER,
            ALREADY_PENDING,
            HAS_FISCAL_ACTIVITY,
            LEGAL_HOLD,
            ORDERS_IN_PROGRESS
        }
    }

    public record UndoResult(Outcome outcome, int restoredLocations) {
        public UndoResult(Outcome outcome) {
            this(outcome, 0);
        }

        public enum Outcome {
            RESTORED,
            NOT_PRODUCTION,
            NOT_PENDING,
            UNDO_WINDOW_EXPIRED
        }
    }

    private final OwnerDeletionPort ownerDeletionPort;
    private final TenantLocationService locations;
    private final TenantDeletionPort deletionPort;
    private final LocationLifecycleService locationLifecycle;
    private final AdminExceptionService adminExceptions;
    private final AdminAuditPort auditPort;
    private final SandboxOwnerDeletionSyncService sandboxSync;
    private final PlatformEnvironment environment;
    private final PlatformAdmins admins;
    private final Clock clock;
    private final ZoneId ordersTimeZone;

    @Autowired
    public OwnerDeletionService(
            OwnerDeletionPort ownerDeletionPort,
            TenantLocationService locations,
            TenantDeletionPort deletionPort,
            LocationLifecycleService locationLifecycle,
            @Autowired(required = false) AdminExceptionService adminExceptions,
            @Autowired(required = false) AdminAuditPort auditPort,
            @Autowired(required = false) SandboxOwnerDeletionSyncService sandboxSync,
            PlatformEnvironment environment,
            PlatformAdmins admins,
            @Autowired(required = false) Clock clock,
            @Value("${fastbite.orders.time-zone:Europe/Madrid}") String ordersTimeZone) {
        this.ownerDeletionPort = Objects.requireNonNull(ownerDeletionPort, "ownerDeletionPort");
        this.locations = Objects.requireNonNull(locations, "locations");
        this.deletionPort = Objects.requireNonNull(deletionPort, "deletionPort");
        this.locationLifecycle = Objects.requireNonNull(locationLifecycle, "locationLifecycle");
        this.adminExceptions = adminExceptions;
        this.auditPort = auditPort;
        this.sandboxSync = sandboxSync;
        this.environment = Objects.requireNonNull(environment, "environment");
        this.admins = Objects.requireNonNull(admins, "admins");
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.ordersTimeZone = ZoneId.of(ordersTimeZone == null || ordersTimeZone.isBlank() ? "Europe/Madrid" : ordersTimeZone);
    }

    public RequestResult requestDeletion(String adminUsername, String ownerUsername, String reason, String lang) {
        if (!environment.production()) {
            return new RequestResult(RequestResult.Outcome.NOT_PRODUCTION);
        }
        String cleanAdmin = requireAdmin(adminUsername);
        if (ownerUsername == null || ownerUsername.isBlank()) {
            return new RequestResult(RequestResult.Outcome.NOT_FOUND);
        }
        String cleanOwner = ownerUsername.strip();
        String cleanReason = validateReason(reason);

        if (admins.isAdmin(cleanOwner)) {
            return new RequestResult(RequestResult.Outcome.PROTECTED_OWNER);
        }
        if (!ownerDeletionPort.ownerExists(cleanOwner)) {
            return new RequestResult(RequestResult.Outcome.NOT_FOUND);
        }
        Optional<PendingOwnerDeletion> existing = ownerDeletionPort.findPending(cleanOwner);
        if (existing.isPresent() && existing.get().pending()) {
            return new RequestResult(RequestResult.Outcome.ALREADY_PENDING, existing.get().eraseAfter(), 0);
        }

        if (adminExceptions != null && adminExceptions.isOwnerUnderLegalHold(cleanOwner)) {
            return new RequestResult(RequestResult.Outcome.LEGAL_HOLD);
        }

        List<TenantLocation> owned = locations.getLocationsByOwner(cleanOwner);
        LocalDateTime todayStart = LocalDate.now(clock.withZone(ordersTimeZone)).atStartOfDay();
        LocalDateTime tomorrowStart = todayStart.plusDays(1);
        for (TenantLocation loc : owned) {
            if (deletionPort.isProtectedTenant(loc.tenantId())) {
                return new RequestResult(RequestResult.Outcome.PROTECTED_OWNER);
            }
            if (loc.isClosed() || deletionPort.hasFiscalOrPaidActivity(loc.tenantId())) {
                return new RequestResult(RequestResult.Outcome.HAS_FISCAL_ACTIVITY);
            }
            if (adminExceptions != null && adminExceptions.isUnderLegalHold(loc.tenantId(), cleanOwner)) {
                return new RequestResult(RequestResult.Outcome.LEGAL_HOLD);
            }
            if (!loc.isPendingDelete() && deletionPort.hasOrdersInProgressToday(loc.tenantId(), todayStart, tomorrowStart)) {
                return new RequestResult(RequestResult.Outcome.ORDERS_IN_PROGRESS);
            }
        }

        Instant now = clock.instant();
        Instant eraseAfter = now.plus(locationLifecycle.undoDays(), ChronoUnit.DAYS);
        List<String> hiddenTenants = new ArrayList<>();
        for (TenantLocation loc : owned) {
            if (loc.isPendingDelete()) {
                if (loc.eraseAfter() != null && loc.eraseAfter().isAfter(eraseAfter)) {
                    eraseAfter = loc.eraseAfter();
                }
                continue;
            }
            LocationLifecycleService.OnBehalfResult res =
                    locationLifecycle.deleteOnBehalf(cleanAdmin, loc.tenantId(), cleanReason, lang);
            if (res.outcome() == LocationLifecycleService.OnBehalfResult.Outcome.DELETED) {
                hiddenTenants.add(loc.tenantId());
                if (res.eraseAfter() != null && res.eraseAfter().isAfter(eraseAfter)) {
                    eraseAfter = res.eraseAfter();
                }
            } else {
                // All-or-nothing (J63): restore every location hidden so far and audit the rollback.
                rollbackHiddenLocations(cleanAdmin, cleanOwner, hiddenTenants, res.outcome().name(), cleanReason);
                return switch (res.outcome()) {
                    case LEGAL_HOLD -> new RequestResult(RequestResult.Outcome.LEGAL_HOLD);
                    case ORDERS_IN_PROGRESS -> new RequestResult(RequestResult.Outcome.ORDERS_IN_PROGRESS);
                    case CLOSED, ALREADY_CLOSED -> new RequestResult(RequestResult.Outcome.HAS_FISCAL_ACTIVITY);
                    case PROTECTED_TENANT -> new RequestResult(RequestResult.Outcome.PROTECTED_OWNER);
                    default -> new RequestResult(RequestResult.Outcome.ORDERS_IN_PROGRESS);
                };
            }
        }

        ownerDeletionPort.scheduleDeletion(cleanOwner, cleanAdmin, cleanReason, now, eraseAfter);
        if (auditPort != null) {
            auditPort.record(
                    cleanAdmin,
                    "OWNER_DELETE_REQUEST",
                    cleanOwner,
                    null,
                    "ACTIVE (" + owned.size() + " locations)",
                    "PENDING_DELETE until " + eraseAfter,
                    cleanReason,
                    now);
        }
        if (sandboxSync != null) {
            sandboxSync.propagate(cleanOwner, PendingSandboxOwnerDeletionPort.Action.HIDE, eraseAfter);
        }
        return new RequestResult(RequestResult.Outcome.SCHEDULED, eraseAfter, hiddenTenants.size());
    }

    public UndoResult undoDeletion(String adminUsername, String ownerUsername, String reason) {
        if (!environment.production()) {
            return new UndoResult(UndoResult.Outcome.NOT_PRODUCTION);
        }
        String cleanAdmin = requireAdmin(adminUsername);
        if (ownerUsername == null || ownerUsername.isBlank()) {
            return new UndoResult(UndoResult.Outcome.NOT_PENDING);
        }
        String cleanOwner = ownerUsername.strip();
        Optional<PendingOwnerDeletion> pendingOpt = ownerDeletionPort.findPending(cleanOwner);
        if (pendingOpt.isEmpty() || !pendingOpt.get().pending()) {
            return new UndoResult(UndoResult.Outcome.NOT_PENDING);
        }
        PendingOwnerDeletion pending = pendingOpt.get();
        Instant now = clock.instant();
        // Conditional delete closes the undo/erase race: fails if erase_after <= now or erase is claimed.
        if (!ownerDeletionPort.cancelDeletion(cleanOwner, now)) {
            return new UndoResult(UndoResult.Outcome.UNDO_WINDOW_EXPIRED);
        }

        int restored = 0;
        for (TenantLocation loc : locations.getLocationsByOwner(cleanOwner)) {
            if (loc.isPendingDelete()) {
                LocationLifecycleService.UndoResult undo = locationLifecycle.undoDelete(cleanOwner, loc.tenantId());
                if (undo.outcome() == LocationLifecycleService.UndoResult.Outcome.RESTORED) {
                    restored++;
                }
            }
        }
        if (auditPort != null) {
            auditPort.record(
                    cleanAdmin,
                    "OWNER_DELETE_UNDO",
                    cleanOwner,
                    null,
                    "PENDING_DELETE until " + pending.eraseAfter(),
                    "ACTIVE (" + restored + " locations restored)",
                    reason == null || reason.isBlank() ? "Admin undo" : reason.strip(),
                    now);
        }
        if (sandboxSync != null) {
            sandboxSync.propagate(cleanOwner, PendingSandboxOwnerDeletionPort.Action.UNDO, null);
        }
        return new UndoResult(UndoResult.Outcome.RESTORED, restored);
    }

    public int eraseDueOwners() {
        if (!environment.production()) {
            return 0;
        }
        Instant now = clock.instant();
        List<PendingOwnerDeletion> due = ownerDeletionPort.dueForErase(now, 20);
        int erased = 0;
        for (PendingOwnerDeletion item : due) {
            String owner = item.ownerUsername();
            if (adminExceptions != null && adminExceptions.isOwnerUnderLegalHold(owner)) {
                continue;
            }
            List<TenantLocation> remaining = locations.getLocationsByOwner(owner);
            if (!remaining.isEmpty()) {
                boolean anyFiscalOrHold = remaining.stream().anyMatch(loc ->
                        loc.isClosed()
                                || deletionPort.hasFiscalOrPaidActivity(loc.tenantId())
                                || (adminExceptions != null && adminExceptions.isUnderLegalHold(loc.tenantId(), owner)));
                if (anyFiscalOrHold) {
                    log.warn("Skipping scheduled owner erase for {}: remaining location has fiscal activity or legal hold", owner);
                }
                continue;
            }
            String token = UUID.randomUUID().toString();
            Instant claimNow = clock.instant();
            if (!ownerDeletionPort.claimForErase(owner, token, claimNow, claimNow.plus(ERASE_CLAIM_LEASE))) {
                continue;
            }
            try {
                boolean completed = ownerDeletionPort.eraseClaimedOwnerAccount(owner, token, clock.instant());
                if (completed) {
                    if (sandboxSync != null) {
                        sandboxSync.propagate(owner, PendingSandboxOwnerDeletionPort.Action.ERASE, null);
                    }
                    erased++;
                }
            } catch (RuntimeException e) {
                log.warn("Failed to erase owner account {}: {}", owner, e.getMessage());
                ownerDeletionPort.releaseClaim(owner, token);
            }
        }
        return erased;
    }

    private void rollbackHiddenLocations(
            String admin,
            String owner,
            List<String> hiddenTenants,
            String failureOutcome,
            String reason) {
        int restored = 0;
        for (String tenantId : hiddenTenants) {
            try {
                LocationLifecycleService.UndoResult undo = locationLifecycle.undoDelete(owner, tenantId);
                if (undo.outcome() == LocationLifecycleService.UndoResult.Outcome.RESTORED) {
                    restored++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not restore location {} during owner-delete rollback for {}: {}", tenantId, owner, e.getMessage());
            }
        }
        if (auditPort != null) {
            auditPort.record(
                    admin,
                    "OWNER_DELETE_ROLLBACK",
                    owner,
                    null,
                    "hidden=" + hiddenTenants.size(),
                    "restored=" + restored + " (failed: " + failureOutcome + ")",
                    reason,
                    clock.instant());
        }
    }

    private String requireAdmin(String adminUsername) {
        if (adminUsername == null || adminUsername.isBlank() || !admins.isAdmin(adminUsername)) {
            throw new IllegalArgumentException("Platform admin is required.");
        }
        return adminUsername.strip();
    }

    private static String validateReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("Reason is required.");
        }
        String clean = reason.strip();
        if (clean.length() > 500) {
            return clean.substring(0, 500);
        }
        return clean;
    }
}
