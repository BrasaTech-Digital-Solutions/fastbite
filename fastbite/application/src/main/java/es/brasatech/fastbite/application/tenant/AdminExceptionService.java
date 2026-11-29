package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.SandboxExceptionSyncService;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * Manages platform-admin exceptions (legal holds, pruning exemptions, custom undo/name-hold
 * windows, NIF trial resets/grants, and delete-on-behalf audit entries).
 * <p>
 * Hard limit: no exception may erase production fiscal records or bypass the 4-year retention /
 * close-only rule.
 */
@Service
public class AdminExceptionService {

    private static final Logger log = LoggerFactory.getLogger(AdminExceptionService.class);

    public static final int MAX_REASON_LENGTH = 500;
    public static final int MAX_OVERRIDE_DAYS = 3650;
    public static final int MAX_TRIAL_GRANT_DAYS = 365;

    private final AdminExceptionStore store;
    private final PlatformAdmins admins;
    private final PlatformEnvironment environment;
    private final TenantLocationService locations;
    private final SubscriptionService subscriptions;
    private final SandboxExceptionSyncService sandboxExceptionSync;
    private final Clock clock;

    @Autowired
    public AdminExceptionService(
            AdminExceptionStore store,
            PlatformAdmins admins,
            PlatformEnvironment environment,
            @Autowired(required = false) TenantLocationService locations,
            @Autowired(required = false) SubscriptionService subscriptions,
            @Autowired(required = false) SandboxExceptionSyncService sandboxExceptionSync,
            @Autowired(required = false) Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.admins = Objects.requireNonNull(admins, "admins");
        this.environment = Objects.requireNonNull(environment, "environment");
        this.locations = locations;
        this.subscriptions = subscriptions;
        this.sandboxExceptionSync = sandboxExceptionSync;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public AdminExceptionService(
            AdminExceptionStore store,
            PlatformAdmins admins,
            PlatformEnvironment environment,
            TenantLocationService locations,
            SubscriptionService subscriptions,
            Clock clock) {
        this(store, admins, environment, locations, subscriptions, null, clock);
    }

    public AdminException createException(
            AdminExceptionType type,
            AdminExceptionTargetType targetType,
            String targetId,
            Integer intValue,
            String reason,
            Instant expiresAt,
            String admin) {
        String cleanAdmin = requireAdmin(admin);
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(targetType, "targetType");
        if (type.isAuditOnly()) {
            throw new IllegalArgumentException("Use the dedicated action for " + type.name());
        }
        validateTargetCompatibility(type, targetType);
        String cleanTarget = normalizeTarget(targetType, targetId);
        String cleanReason = validateReason(reason);
        Instant now = clock.instant();
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            throw new IllegalArgumentException("Expiry must be in the future.");
        }
        Integer validatedInt = validateIntValue(type, intValue);

        AdminException saved = store.save(new AdminException(
                UUID.randomUUID(),
                type,
                targetType,
                cleanTarget,
                validatedInt,
                cleanReason,
                cleanAdmin,
                now,
                expiresAt,
                null,
                null));
        log.info("Platform admin '{}' set exception type={} target={}:{}", cleanAdmin, type, targetType, cleanTarget);
        if (sandboxExceptionSync != null) {
            sandboxExceptionSync.mirrorCreateNowOrEnqueue(saved);
        }
        return saved;
    }

    public AdminException removeException(UUID id, String admin) {
        String cleanAdmin = requireAdmin(admin);
        if (id == null) {
            throw new IllegalArgumentException("Exception ID is required.");
        }
        AdminException existing = store.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Exception not found."));
        if (existing.type().isAuditOnly()) {
            throw new IllegalArgumentException("Audit entries cannot be removed.");
        }
        Instant now = clock.instant();
        boolean removed = store.markRemoved(id, cleanAdmin, now);
        if (!removed) {
            throw new IllegalArgumentException("Exception is already removed.");
        }
        log.info("Platform admin '{}' removed exception id={} type={} target={}:{}",
                cleanAdmin, id, existing.type(), existing.targetType(), existing.targetId());
        AdminException updated = store.findById(id).orElse(new AdminException(
                existing.id(), existing.type(), existing.targetType(), existing.targetId(),
                existing.intValue(), existing.reason(), existing.createdBy(), existing.createdAt(),
                existing.expiresAt(), cleanAdmin, now));
        if (sandboxExceptionSync != null) {
            sandboxExceptionSync.mirrorRemoveNowOrEnqueue(updated);
        }
        return updated;
    }

    public NifTrialPort.NifTrial resetNifTrial(String nif, String reason, String admin) {
        String cleanAdmin = requireAdmin(admin);
        if (!environment.production()) {
            throw new IllegalStateException("NIF trial changes are only available in production.");
        }
        if (subscriptions == null) {
            throw new IllegalStateException("Subscription service is unavailable.");
        }
        String cleanNif = normalizeTarget(AdminExceptionTargetType.NIF, nif);
        String cleanReason = validateReason(reason);
        NifTrialPort.NifTrial reset = subscriptions.resetNifTrial(cleanNif, cleanAdmin);
        Instant now = clock.instant();
        store.save(new AdminException(
                UUID.randomUUID(),
                AdminExceptionType.NIF_TRIAL_RESET,
                AdminExceptionTargetType.NIF,
                reset.nif(),
                null,
                cleanReason,
                cleanAdmin,
                now,
                null,
                null,
                null));
        log.info("Platform admin '{}' set exception type={} target=NIF:{}",
                cleanAdmin, AdminExceptionType.NIF_TRIAL_RESET, reset.nif());
        return reset;
    }

    public NifTrialPort.NifTrial grantNifTrialDays(String nif, int extraDays, String reason, String admin) {
        String cleanAdmin = requireAdmin(admin);
        if (!environment.production()) {
            throw new IllegalStateException("NIF trial changes are only available in production.");
        }
        if (subscriptions == null) {
            throw new IllegalStateException("Subscription service is unavailable.");
        }
        if (extraDays < 1 || extraDays > MAX_TRIAL_GRANT_DAYS) {
            throw new IllegalArgumentException("Extra days must be between 1 and " + MAX_TRIAL_GRANT_DAYS + ".");
        }
        String cleanNif = normalizeTarget(AdminExceptionTargetType.NIF, nif);
        String cleanReason = validateReason(reason);
        NifTrialPort.NifTrial extended = subscriptions.grantNifTrialDays(cleanNif, cleanAdmin, extraDays);
        Instant now = clock.instant();
        store.save(new AdminException(
                UUID.randomUUID(),
                AdminExceptionType.NIF_TRIAL_GRANT_DAYS,
                AdminExceptionTargetType.NIF,
                extended.nif(),
                extraDays,
                cleanReason,
                cleanAdmin,
                now,
                null,
                null,
                null));
        log.info("Platform admin '{}' set exception type={} target=NIF:{} days={}",
                cleanAdmin, AdminExceptionType.NIF_TRIAL_GRANT_DAYS, extended.nif(), extraDays);
        return extended;
    }

    public AdminException recordDeleteOnBehalf(String tenantId, String reason, String admin) {
        String cleanAdmin = requireAdmin(admin);
        String cleanTarget = normalizeTarget(AdminExceptionTargetType.LOCATION, tenantId);
        String cleanReason = validateReason(reason);
        Instant now = clock.instant();
        AdminException saved = store.save(new AdminException(
                UUID.randomUUID(),
                AdminExceptionType.ADMIN_DELETE_ON_BEHALF,
                AdminExceptionTargetType.LOCATION,
                cleanTarget,
                null,
                cleanReason,
                cleanAdmin,
                now,
                null,
                null,
                null));
        log.info("Platform admin '{}' recorded exception type={} target=LOCATION:{}",
                cleanAdmin, AdminExceptionType.ADMIN_DELETE_ON_BEHALF, cleanTarget);
        return saved;
    }

    public List<AdminException> listActive(String admin) {
        requireAdmin(admin);
        return store.findActive(clock.instant());
    }

    public List<AdminException> listAll(String admin) {
        requireAdmin(admin);
        return store.findAll();
    }

    public boolean isOwnerUnderLegalHold(String ownerUsername) {
        if (ownerUsername == null || ownerUsername.isBlank()) {
            return false;
        }
        return hasActiveType(AdminExceptionTargetType.OWNER, ownerUsername.strip(), AdminExceptionType.LEGAL_HOLD, clock.instant());
    }

    public boolean isUnderLegalHold(String tenantId, String ownerUsername) {
        if (tenantId == null || tenantId.isBlank()) {
            return false;
        }
        Instant now = clock.instant();
        if (hasActiveType(AdminExceptionTargetType.LOCATION, tenantId, AdminExceptionType.LEGAL_HOLD, now)) {
            return true;
        }
        String owner = resolveOwner(tenantId, ownerUsername);
        return owner != null
                && hasActiveType(AdminExceptionTargetType.OWNER, owner, AdminExceptionType.LEGAL_HOLD, now);
    }

    /**
     * Returns {@code true} when a location is fully exempt from pruning (either under an active
     * legal hold or an active pruning exemption with no day limit, on the location or its owner).
     */
    public boolean isPruningExempt(String tenantId, String ownerUsername) {
        if (tenantId == null || tenantId.isBlank()) {
            return false;
        }
        if (isUnderLegalHold(tenantId, ownerUsername)) {
            return true;
        }
        Instant now = clock.instant();
        if (hasFullPruningExemption(AdminExceptionTargetType.LOCATION, tenantId, now)) {
            return true;
        }
        String owner = resolveOwner(tenantId, ownerUsername);
        return owner != null && hasFullPruningExemption(AdminExceptionTargetType.OWNER, owner, now);
    }

    /**
     * Returns the effective pruning timer in days for a location, or {@link OptionalInt#empty()}
     * when the location is fully exempt from pruning (legal hold or indefinite pruning exemption).
     */
    public OptionalInt effectivePruningDays(String tenantId, String ownerUsername, int defaultDays) {
        if (isPruningExempt(tenantId, ownerUsername)) {
            return OptionalInt.empty();
        }
        Instant now = clock.instant();
        int maxDays = defaultDays;
        maxDays = Math.max(maxDays, maxActiveIntValue(AdminExceptionTargetType.LOCATION, tenantId, AdminExceptionType.PRUNING_EXEMPT, now).orElse(0));
        String owner = resolveOwner(tenantId, ownerUsername);
        if (owner != null) {
            maxDays = Math.max(maxDays, maxActiveIntValue(AdminExceptionTargetType.OWNER, owner, AdminExceptionType.PRUNING_EXEMPT, now).orElse(0));
        }
        return OptionalInt.of(maxDays);
    }

    public OptionalInt undoWindowDaysOverride(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return OptionalInt.empty();
        }
        return maxActiveIntValue(AdminExceptionTargetType.LOCATION, tenantId, AdminExceptionType.UNDO_WINDOW_DAYS, clock.instant());
    }

    public int effectiveUndoDays(String tenantId, int defaultUndoDays) {
        return undoWindowDaysOverride(tenantId).orElse(defaultUndoDays);
    }

    public OptionalInt nameHoldDaysOverride(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return OptionalInt.empty();
        }
        return maxActiveIntValue(AdminExceptionTargetType.LOCATION, tenantId, AdminExceptionType.NAME_HOLD_DAYS, clock.instant());
    }

    public int effectiveNameHoldDays(String tenantId, int defaultNameHoldDays) {
        return nameHoldDaysOverride(tenantId).orElse(defaultNameHoldDays);
    }

    public String requireAdmin(String admin) {
        if (admin == null || admin.isBlank() || !admins.isAdmin(admin)) {
            throw new IllegalArgumentException("Only a platform administrator may manage exceptions.");
        }
        return admin.strip();
    }

    public String validateReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("Reason is required.");
        }
        String trimmed = reason.strip();
        if (trimmed.length() > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException("Reason must be at most " + MAX_REASON_LENGTH + " characters.");
        }
        return trimmed;
    }

    private boolean hasActiveType(AdminExceptionTargetType targetType, String targetId, AdminExceptionType type, Instant now) {
        return store.findActiveForTarget(targetType, targetId, now).stream()
                .anyMatch(e -> e.type() == type && e.isActive(now));
    }

    private boolean hasFullPruningExemption(AdminExceptionTargetType targetType, String targetId, Instant now) {
        return store.findActiveForTarget(targetType, targetId, now).stream()
                .anyMatch(e -> e.type() == AdminExceptionType.PRUNING_EXEMPT && e.isActive(now) && e.intValue() == null);
    }

    private OptionalInt maxActiveIntValue(AdminExceptionTargetType targetType, String targetId, AdminExceptionType type, Instant now) {
        return store.findActiveForTarget(targetType, targetId, now).stream()
                .filter(e -> e.type() == type && e.isActive(now) && e.intValue() != null && e.intValue() > 0)
                .mapToInt(AdminException::intValue)
                .max();
    }

    private String resolveOwner(String tenantId, String ownerUsername) {
        if (ownerUsername != null && !ownerUsername.isBlank()) {
            return ownerUsername.strip();
        }
        if (locations == null || tenantId == null || tenantId.isBlank()) {
            return null;
        }
        return locations.getLocation(tenantId)
                .map(TenantLocation::ownerUsername)
                .filter(o -> o != null && !o.isBlank())
                .orElse(null);
    }

    private static void validateTargetCompatibility(AdminExceptionType type, AdminExceptionTargetType targetType) {
        switch (type) {
            case LEGAL_HOLD, PRUNING_EXEMPT -> {
                if (targetType != AdminExceptionTargetType.LOCATION && targetType != AdminExceptionTargetType.OWNER) {
                    throw new IllegalArgumentException(type.name() + " applies to LOCATION or OWNER targets only.");
                }
            }
            case UNDO_WINDOW_DAYS, NAME_HOLD_DAYS -> {
                if (targetType != AdminExceptionTargetType.LOCATION) {
                    throw new IllegalArgumentException(type.name() + " applies to LOCATION targets only.");
                }
            }
            default -> throw new IllegalArgumentException("Unsupported exception type: " + type);
        }
    }

    private static Integer validateIntValue(AdminExceptionType type, Integer intValue) {
        return switch (type) {
            case LEGAL_HOLD -> null;
            case PRUNING_EXEMPT -> {
                if (intValue == null) {
                    yield null;
                }
                if (intValue < 1 || intValue > MAX_OVERRIDE_DAYS) {
                    throw new IllegalArgumentException("Days must be between 1 and " + MAX_OVERRIDE_DAYS + ".");
                }
                yield intValue;
            }
            case UNDO_WINDOW_DAYS, NAME_HOLD_DAYS -> {
                if (intValue == null || intValue < 1 || intValue > MAX_OVERRIDE_DAYS) {
                    throw new IllegalArgumentException("Days must be between 1 and " + MAX_OVERRIDE_DAYS + ".");
                }
                yield intValue;
            }
            default -> intValue;
        };
    }

    private static String normalizeTarget(AdminExceptionTargetType targetType, String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalArgumentException("Target is required.");
        }
        String trimmed = targetId.strip();
        if (trimmed.length() > 160) {
            throw new IllegalArgumentException("Target identifier is too long.");
        }
        return switch (targetType) {
            case NIF -> {
                String upper = trimmed.toUpperCase(Locale.ROOT);
                if (upper.length() > 16) {
                    throw new IllegalArgumentException("Invalid NIF.");
                }
                yield upper;
            }
            case LOCATION -> trimmed.toLowerCase(Locale.ROOT);
            case OWNER -> trimmed;
        };
    }
}
