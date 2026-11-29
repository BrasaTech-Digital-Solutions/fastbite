package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.application.mail.AccountMailOutboxPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxLinkPort;
import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import es.brasatech.fastbite.domain.tenant.SandboxPruningAction;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettings;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettingsAudit;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Evaluates and prunes never-promoted sandbox locations according to DB-backed settings and
 * per-owner/per-location admin exceptions.
 * <p>
 * Sandbox-only: never runs in production, never touches promoted locations (or locations when
 * production returns anything other than HTTP 200 with {@code exists=false}), never hides a
 * location without a prior warning notice and grace period, respects post-undo grace windows,
 * and defaults to global dry-run mode locked behind {@code fastbite.sandbox.pruning.live-allowed}.
 */
@Service
public class SandboxPruningService {

    private static final Logger log = LoggerFactory.getLogger(SandboxPruningService.class);

    public static final Duration CLAIM_LEASE = Duration.ofMinutes(15);
    public static final Duration WAKE_LEASE = CLAIM_LEASE;
    public static final Duration WAKE_HEARTBEAT_INTERVAL = Duration.ofMinutes(2);
    public static final Duration SLEEPING_CACHE_TTL = Duration.ofSeconds(15);
    public static final Duration RESTORED_ARCHIVE_GRACE = Duration.ofDays(7);
    public static final Duration ARCHIVE_TENANT_BUDGET = Duration.ofSeconds(30);
    public static final Duration EVALUATION_COOLDOWN = Duration.ofHours(6);
    private static final ScheduledExecutorService WAKE_HEARTBEAT = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sandbox-wake-heartbeat");
        t.setDaemon(true);
        return t;
    });
    public static final Duration ACTIVITY_THROTTLE = Duration.ofHours(24);
    public static final int DEFAULT_BATCH_SIZE = 20;
    public static final int MAX_CONSECUTIVE_UNREACHABLE = 2;
    public static final int MAX_DAYS = 3650;
    public static final int MAX_RETENTION_MONTHS = 120;
    private static final int MAX_THROTTLE_ENTRIES = 10_000;
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy")
            .withZone(ZoneId.of("Europe/Madrid"));

    public static final String PURPOSE_IDLE_WARN = "SANDBOX_PRUNE_IDLE_WARN";
    public static final String PURPOSE_PROMOTE_WARN1 = "SANDBOX_PRUNE_PROMOTE_WARN1";
    public static final String PURPOSE_PROMOTE_WARN2 = "SANDBOX_PRUNE_PROMOTE_WARN2";
    public static final String PURPOSE_PROMOTE_DEADLINE = "SANDBOX_PRUNE_PROMOTE_DEADLINE";
    public static final String PURPOSE_HIDDEN = "SANDBOX_PRUNE_HIDDEN";
    public static final String PURPOSE_LIVE_DROPPED = "SANDBOX_PRUNE_LIVE_DROPPED";
    public static final String PURPOSE_LIVE_ARCHIVED = "SANDBOX_PRUNE_LIVE_ARCHIVED";

    public enum WakeResult {
        ALREADY_AWAKE,
        REBUILT_FROM_PRODUCTION,
        RESTORED_FROM_ARCHIVE,
        IN_PROGRESS,
        FAILED
    }

    public record RunSummary(
            int evaluated,
            int emailsQueued,
            int hidden,
            int skippedPromoted,
            int skippedExempt,
            int skippedUnreachable,
            boolean dryRun,
            int dropped,
            int archived,
            int archivesExpired) {
        public RunSummary(
                int evaluated,
                int emailsQueued,
                int hidden,
                int skippedPromoted,
                int skippedExempt,
                int skippedUnreachable,
                boolean dryRun) {
            this(evaluated, emailsQueued, hidden, skippedPromoted, skippedExempt, skippedUnreachable, dryRun, 0, 0, 0);
        }

        public static final RunSummary EMPTY = new RunSummary(0, 0, 0, 0, 0, 0, true, 0, 0, 0);
    }

    public record LocationView(
            String tenantId,
            String ownerUsername,
            Instant createdAt,
            Instant lastLoginAt,
            SandboxPruningStage stage,
            SandboxPruningAction nextAction,
            Instant nextActionAt,
            boolean legalHold,
            boolean pruningExempt,
            Integer customPruningDays,
            SandboxPruningAction dryRunWouldAction,
            Instant dryRunWouldAt,
            Instant lastEvaluatedAt,
            Instant archiveExpiresAt,
            boolean sleeping) {
        public LocationView(
                String tenantId,
                String ownerUsername,
                Instant createdAt,
                Instant lastLoginAt,
                SandboxPruningStage stage,
                SandboxPruningAction nextAction,
                Instant nextActionAt,
                boolean legalHold,
                boolean pruningExempt,
                Integer customPruningDays,
                SandboxPruningAction dryRunWouldAction,
                Instant dryRunWouldAt,
                Instant lastEvaluatedAt) {
            this(tenantId, ownerUsername, createdAt, lastLoginAt, stage, nextAction, nextActionAt,
                    legalHold, pruningExempt, customPruningDays, dryRunWouldAction, dryRunWouldAt, lastEvaluatedAt,
                    null, false);
        }
    }

    private record EffectiveThresholds(
            int idleWarnDays,
            int idleHideDays,
            int promoteWarn1Days,
            int promoteWarn2Days,
            int promoteDeadlineDays,
            int promoteHideGraceDays,
            int undoGraceDays) {
    }

    private record PlannedEvaluation(
            SandboxPruningStage stage,
            SandboxPruningAction dueAction,
            SandboxPruningAction nextAction,
            Instant nextActionAt) {
    }

    private final SandboxPruningStore store;
    private final TenantLocationService locations;
    private final TenantDeletionPort deletionPort;
    private final AdminExceptionService adminExceptions;
    private final AccountMailOutboxPort mailOutbox;
    private final PlatformEnvironment environment;
    private final PlatformLink link;
    private final SandboxLinkPort sandboxLink;
    private final PlatformAdmins admins;
    private final Clock clock;
    private final boolean liveAllowed;
    private record CachedSleep(boolean sleeping, Instant expiresAt) {
    }

    private final TenantBackupRestorePort backupRestorePort;
    private final SandboxArchiveStoragePort archiveStorage;
    private final ConcurrentHashMap<String, Instant> recentActivity = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedSleep> sleepingCache = new ConcurrentHashMap<>();

    @Autowired
    public SandboxPruningService(
            SandboxPruningStore store,
            TenantLocationService locations,
            TenantDeletionPort deletionPort,
            @Autowired(required = false) AdminExceptionService adminExceptions,
            @Autowired(required = false) AccountMailOutboxPort mailOutbox,
            PlatformEnvironment environment,
            @Autowired(required = false) PlatformLink link,
            @Autowired(required = false) SandboxLinkPort sandboxLink,
            PlatformAdmins admins,
            @Autowired(required = false) Clock clock,
            @Value("${fastbite.sandbox.pruning.live-allowed:false}") boolean liveAllowed,
            @Autowired(required = false) TenantBackupRestorePort backupRestorePort,
            @Autowired(required = false) SandboxArchiveStoragePort archiveStorage) {
        this.store = Objects.requireNonNull(store, "store");
        this.locations = Objects.requireNonNull(locations, "locations");
        this.deletionPort = Objects.requireNonNull(deletionPort, "deletionPort");
        this.adminExceptions = adminExceptions;
        this.mailOutbox = mailOutbox;
        this.environment = Objects.requireNonNull(environment, "environment");
        this.link = link;
        this.sandboxLink = sandboxLink;
        this.admins = Objects.requireNonNull(admins, "admins");
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.liveAllowed = liveAllowed;
        this.backupRestorePort = backupRestorePort;
        this.archiveStorage = archiveStorage;
    }

    public SandboxPruningService(
            SandboxPruningStore store,
            TenantLocationService locations,
            TenantDeletionPort deletionPort,
            AdminExceptionService adminExceptions,
            AccountMailOutboxPort mailOutbox,
            PlatformEnvironment environment,
            PlatformLink link,
            SandboxLinkPort sandboxLink,
            PlatformAdmins admins,
            Clock clock,
            boolean liveAllowed) {
        this(store, locations, deletionPort, adminExceptions, mailOutbox,
                environment, link, sandboxLink, admins, clock, liveAllowed, null, null);
    }

    public SandboxPruningService(
            SandboxPruningStore store,
            TenantLocationService locations,
            TenantDeletionPort deletionPort,
            AdminExceptionService adminExceptions,
            AccountMailOutboxPort mailOutbox,
            PlatformEnvironment environment,
            PlatformLink link,
            SandboxLinkPort sandboxLink,
            PlatformAdmins admins,
            Clock clock) {
        this(store, locations, deletionPort, adminExceptions, mailOutbox,
                environment, link, sandboxLink, admins, clock, false, null, null);
    }

    public boolean isAvailable() {
        return environment.sandbox();
    }

    public boolean isLiveAllowed() {
        return liveAllowed;
    }

    public void recordTenantLogin(String tenantId) {
        if (!environment.sandbox() || tenantId == null || tenantId.isBlank()) {
            return;
        }
        String clean = tenantId.strip();
        Instant now = clock.instant();
        try {
            store.recordLogin(clean, now);
            rememberActivity(clean, now);
        } catch (RuntimeException e) {
            log.warn("Could not record sandbox login for location '{}': {}", clean, e.getMessage());
        }
    }

    public void recordOwnerLogin(String ownerUsername) {
        if (!environment.sandbox() || ownerUsername == null || ownerUsername.isBlank()) {
            return;
        }
        try {
            Instant now = clock.instant();
            for (TenantLocation loc : locations.getLocationsByOwner(ownerUsername.strip())) {
                if (loc != null && loc.tenantId() != null && !deletionPort.isProtectedTenant(loc.tenantId())) {
                    store.recordLogin(loc.tenantId(), now);
                    rememberActivity(loc.tenantId(), now);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Could not record sandbox login for owner '{}': {}", ownerUsername, e.getMessage());
        }
    }

    /**
     * Records authenticated request activity at most once per 24 hours per tenant using an
     * in-memory throttle, so long-lived POS/staff sessions do not look idle without writing on
     * every request.
     */
    public void recordActivityThrottled(String tenantId) {
        if (!environment.sandbox() || tenantId == null || tenantId.isBlank()) {
            return;
        }
        String clean = tenantId.strip();
        if (deletionPort.isProtectedTenant(clean)) {
            return;
        }
        Instant now = clock.instant();
        Instant last = recentActivity.get(clean);
        if (last != null && now.isBefore(last.plus(ACTIVITY_THROTTLE))) {
            return;
        }
        try {
            store.recordLogin(clean, now);
            rememberActivity(clean, now);
        } catch (RuntimeException e) {
            log.warn("Could not record throttled sandbox activity for '{}': {}", clean, e.getMessage());
        }
    }

    /**
     * Records that a hidden sandbox location was restored via undo, granting a fresh grace window
     * ({@code undo_grace_days}) before pruning may hide it again.
     */
    public void recordUndo(String tenantId) {
        if (!environment.sandbox() || tenantId == null || tenantId.isBlank()) {
            return;
        }
        try {
            store.recordUndo(tenantId.strip(), clock.instant());
        } catch (RuntimeException e) {
            log.warn("Could not record sandbox undo for '{}': {}", tenantId, e.getMessage());
        }
    }

    /**
     * Deletes the pruning state row when a sandbox location is permanently erased so orphan rows
     * never accumulate.
     */
    public void deleteState(String tenantId) {
        if (!environment.sandbox() || tenantId == null || tenantId.isBlank()) {
            return;
        }
        String clean = tenantId.strip();
        recentActivity.remove(clean);
        sleepingCache.remove(clean);
        try {
            if (archiveStorage != null) {
                store.findState(clean).ifPresent(state -> {
                    deleteArchiveQuietly(state.archivePath(), clean);
                    deleteArchiveQuietly(state.restoredArchivePath(), clean);
                });
            }
            store.deleteState(clean);
            sleepingCache.remove(clean);
            recentActivity.remove(clean);
        } catch (RuntimeException e) {
            log.warn("Could not delete sandbox pruning state for '{}': {}", clean, e.getMessage());
        }
    }

    private void deleteArchiveQuietly(String archivePath, String tenantId) {
        if (archivePath == null || archivePath.isBlank() || archiveStorage == null) {
            return;
        }
        try {
            archiveStorage.deleteArchive(archivePath);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not delete sandbox archive '{}' for erased location '{}': {}",
                    archivePath, tenantId, e.getMessage());
        }
    }

    /** Records the deterministic bundle hash of the latest applied promotion for a sandbox location. */
    public void recordPromotedBundleHash(String tenantId, String bundleHash) {
        if (!environment.sandbox() || tenantId == null || tenantId.isBlank()) {
            return;
        }
        if (bundleHash == null || bundleHash.isBlank()) {
            clearPromotedBundleHash(tenantId);
            return;
        }
        try {
            store.recordPromotedBundleHash(tenantId.strip(), bundleHash.strip());
        } catch (RuntimeException e) {
            log.warn("Could not record promoted bundle hash for '{}': {}", tenantId, e.getMessage());
        }
    }

    /** Clears the recorded promoted bundle hash (e.g. after Promotion Undo) so idle pruning protects the sandbox draft. */
    public void clearPromotedBundleHash(String tenantId) {
        if (!environment.sandbox() || tenantId == null || tenantId.isBlank()) {
            return;
        }
        try {
            store.clearPromotedBundleHash(tenantId.strip());
        } catch (RuntimeException e) {
            log.warn("Could not clear promoted bundle hash for '{}': {}", tenantId, e.getMessage());
        }
    }

    /**
     * If this linked sandbox has no unpromoted local changes (matches {@code last_promoted_bundle_hash}
     * and has no sandbox-only staff), checks production's current setup hash under a DB {@code wake_token}
     * lease and pulls/imports production's setup bundle ONLY when it actually differs.
     * Best-effort: never fails sandbox entry; concurrent entries result in at most one import.
     */
    public boolean syncFromProductionIfClean(String tenantId, String ownerUsername) {
        if (!environment.sandbox() || !isLinkedSandbox() || sandboxLink == null || backupRestorePort == null
                || tenantId == null || tenantId.isBlank()) {
            return false;
        }
        String clean = tenantId.strip();
        SandboxPruningState initial = store.findState(clean).orElse(null);
        if (initial == null || initial.isSleeping() || hasUnpromotedChanges(clean, initial)) {
            return false;
        }
        String effectiveOwner = ownerUsername;
        if (effectiveOwner == null || effectiveOwner.isBlank()) {
            effectiveOwner = locations.getLocation(clean).map(TenantLocation::ownerUsername).orElse(null);
        }
        if (effectiveOwner == null || effectiveOwner.isBlank()) {
            return false;
        }

        Instant now = clock.instant();
        String wakeToken = UUID.randomUUID().toString();
        if (!store.claimSyncWake(clean, wakeToken, now, now.plus(WAKE_LEASE))) {
            return false;
        }
        ScheduledFuture<?> heartbeat = startWakeHeartbeat(clean, wakeToken);
        Path tempBundle = null;
        try {
            SandboxPruningState state = store.findState(clean).orElse(null);
            if (state == null || state.isSleeping() || hasUnpromotedChanges(clean, state)) {
                return false;
            }
            String currentHash = state.lastPromotedBundleHash();
            var remoteHash = sandboxLink.fetchProductionSetupBundleHash(clean, effectiveOwner);
            if (remoteHash.isPresent() && currentHash != null && remoteHash.get().equalsIgnoreCase(currentHash.strip())) {
                return false;
            }
            tempBundle = Files.createTempFile("fastbite-sync-" + clean + "-", ".zip");
            try (InputStream in = sandboxLink.streamProductionSetupBundle(
                    clean, effectiveOwner, SandboxLinkPort.DEFAULT_MAX_BUNDLE_BYTES);
                 OutputStream out = Files.newOutputStream(tempBundle)) {
                in.transferTo(out);
            }
            String downloadedHash;
            try (InputStream in = Files.newInputStream(tempBundle)) {
                downloadedHash = backupRestorePort.computeProductionBundleHash(in);
            }
            if (downloadedHash != null && !downloadedHash.isBlank()
                    && currentHash != null && downloadedHash.equalsIgnoreCase(currentHash.strip())) {
                return false;
            }
            if (!store.renewWake(clean, wakeToken, clock.instant().plus(WAKE_LEASE))) {
                log.warn("Lost wake lock before clean-sandbox sync import for '{}'; aborting", clean);
                return false;
            }
            try (InputStream in = Files.newInputStream(tempBundle)) {
                backupRestorePort.importProductionBundle(clean, in);
            }
            String updatedHash = downloadedHash != null && !downloadedHash.isBlank()
                    ? downloadedHash
                    : backupRestorePort.computeProductionBundleHash(clean);
            if (updatedHash != null && !updatedHash.isBlank()) {
                store.recordPromotedBundleHash(clean, updatedHash);
            }
            log.info("Synced clean sandbox '{}' setup from production", clean);
            return true;
        } catch (IOException | RuntimeException e) {
            log.warn("Could not auto-sync clean sandbox '{}' from production: {}", clean, e.getMessage());
            return false;
        } finally {
            heartbeat.cancel(false);
            try {
                store.releaseWake(clean, wakeToken);
            } catch (RuntimeException e) {
                log.warn("Could not release sync wake lock for '{}': {}", clean, e.getMessage());
            }
            if (tempBundle != null) {
                try {
                    Files.deleteIfExists(tempBundle);
                } catch (IOException ignored) {
                }
            }
        }
    }

    public boolean isSleeping(String tenantId) {
        if (!environment.sandbox() || tenantId == null || tenantId.isBlank()) {
            return false;
        }
        String clean = tenantId.strip();
        Instant now = clock.instant();
        CachedSleep cached = sleepingCache.get(clean);
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.sleeping();
        }
        return isSleepingFresh(clean);
    }

    /**
     * Bypasses and refreshes the short-lived {@link #isSleeping(String)} cache by querying the DB directly.
     */
    public boolean isSleepingFresh(String tenantId) {
        if (!environment.sandbox() || tenantId == null || tenantId.isBlank()) {
            return false;
        }
        String clean = tenantId.strip();
        sleepingCache.remove(clean);
        boolean sleeping = store.findState(clean).map(SandboxPruningState::isSleeping).orElse(false);
        cacheSleeping(clean, sleeping);
        return sleeping;
    }

    private void cacheSleeping(String tenantId, boolean sleeping) {
        if (sleepingCache.size() >= MAX_THROTTLE_ENTRIES) {
            sleepingCache.clear();
        }
        sleepingCache.put(tenantId, new CachedSleep(sleeping, clock.instant().plus(SLEEPING_CACHE_TTL)));
    }

    /**
     * Atomically consumes the one-time "restored from sleeping archive" banner flag for the location.
     */
    public boolean consumeRestoredBanner(String tenantId) {
        if (!environment.sandbox() || tenantId == null || tenantId.isBlank()) {
            return false;
        }
        try {
            return store.consumeRestoredBanner(tenantId.strip());
        } catch (RuntimeException e) {
            log.warn("Could not consume restored banner flag for '{}': {}", tenantId, e.getMessage());
            return false;
        }
    }

    /**
     * If the sandbox location is currently archived, streams its verified archive ZIP directly to {@code out}
     * and returns {@code true} so the email's "Download configuration" link works even before waking up.
     */
    public boolean streamArchiveIfPresent(String tenantId, OutputStream out) throws IOException {
        if (!environment.sandbox() || archiveStorage == null || tenantId == null || tenantId.isBlank()) {
            return false;
        }
        String clean = tenantId.strip();
        SandboxPruningState state = store.findState(clean).orElse(null);
        if (state == null || !state.isArchived()) {
            return false;
        }
        if (!archiveStorage.verifyArchive(state.archivePath(), state.archiveSizeBytes(), state.archiveSha256())) {
            throw new IOException("Archived sandbox bundle failed integrity verification for " + clean);
        }
        try (InputStream in = archiveStorage.openArchive(state.archivePath())) {
            in.transferTo(out);
        }
        return true;
    }

    /**
     * Wakes a sleeping (dropped or archived) live sandbox location when the owner or staff opens it,
     * coordinated across instances via a DB wake claim ({@code wake_token}, {@code wake_expires_at}):
     * <ul>
     *   <li>If another instance already holds the wake claim, returns {@link WakeResult#IN_PROGRESS}.</li>
     *   <li>If archived: verifies the archive, recreates the schema, restores from the archive, sets the
     *       one-time restored banner flag, and schedules the zip for delayed cleanup after 7 days (never
     *       deleting at wake time). On failure, releases the wake claim and keeps the archive intact.</li>
     *   <li>If dropped without archive: fetches production's current setup bundle over the existing signed link,
     *       recreates the schema, imports the bundle, and records the new promoted bundle hash.</li>
     * </ul>
     */
    public WakeResult ensureAwake(String tenantId, String ownerUsername) {
        if (!environment.sandbox() || tenantId == null || tenantId.isBlank()) {
            return WakeResult.ALREADY_AWAKE;
        }
        String clean = tenantId.strip();
        SandboxPruningState initial = store.findState(clean).orElse(null);
        if (initial == null || !initial.isSleeping()) {
            return WakeResult.ALREADY_AWAKE;
        }
        Instant now = clock.instant();
        String wakeToken = UUID.randomUUID().toString();
        if (!store.claimWake(clean, wakeToken, now, now.plus(WAKE_LEASE))) {
            SandboxPruningState recheck = store.findState(clean).orElse(null);
            if (recheck == null || !recheck.isSleeping()) {
                return WakeResult.ALREADY_AWAKE;
            }
            return WakeResult.IN_PROGRESS;
        }
        SandboxPruningState state = store.findState(clean).orElse(null);
        if (state == null || !state.isSleeping()) {
            store.releaseWake(clean, wakeToken);
            return WakeResult.ALREADY_AWAKE;
        }
        if (state.isArchived()) {
            return restoreFromArchive(clean, state, wakeToken, now);
        }
        return rebuildFromProduction(clean, ownerUsername, wakeToken, now);
    }

    private ScheduledFuture<?> startWakeHeartbeat(String tenantId, String wakeToken) {
        long intervalSeconds = WAKE_HEARTBEAT_INTERVAL.toSeconds();
        return WAKE_HEARTBEAT.scheduleAtFixedRate(() -> {
            try {
                store.renewWake(tenantId, wakeToken, clock.instant().plus(WAKE_LEASE));
            } catch (RuntimeException e) {
                log.warn("Could not renew wake lease for '{}': {}", tenantId, e.getMessage());
            }
        }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    }

    private WakeResult restoreFromArchive(String tenantId, SandboxPruningState state, String wakeToken, Instant now) {
        if (archiveStorage == null || backupRestorePort == null) {
            log.error("Cannot restore archived sandbox '{}': archive storage or backup port unavailable", tenantId);
            store.releaseWake(tenantId, wakeToken);
            return WakeResult.FAILED;
        }
        String archivePath = state.archivePath();
        ScheduledFuture<?> heartbeat = startWakeHeartbeat(tenantId, wakeToken);
        try {
            if (!archiveStorage.verifyArchive(archivePath, state.archiveSizeBytes(), state.archiveSha256())) {
                log.error("Archive integrity check failed before restoring sandbox '{}'; keeping archive '{}'",
                        tenantId, archivePath);
                store.releaseWake(tenantId, wakeToken);
                return WakeResult.FAILED;
            }
            deletionPort.provisionTenantSchema(tenantId);
            // Renew and verify we still own the wake lease right before importing into the schema.
            if (!store.renewWake(tenantId, wakeToken, clock.instant().plus(WAKE_LEASE))) {
                log.warn("Lost wake lock before archive import for '{}'; aborting restore", tenantId);
                store.releaseWake(tenantId, wakeToken);
                return WakeResult.IN_PROGRESS;
            }
            try (InputStream in = archiveStorage.openArchive(archivePath)) {
                backupRestorePort.importRestore(tenantId, in);
            }
            // Delete any older previously-restored archive before overwriting restored_archive_path (no orphan zips).
            if (state.restoredArchivePath() != null && !state.restoredArchivePath().isBlank()
                    && !state.restoredArchivePath().equals(archivePath)) {
                deleteArchiveQuietly(state.restoredArchivePath(), tenantId);
            }
            // Keep the newly restored zip on storage for 7 days; the pruning job cleans it up after the grace window.
            Instant deleteAfter = now.plus(RESTORED_ARCHIVE_GRACE);
            if (!store.markAwakeFromArchive(tenantId, wakeToken, archivePath, deleteAfter, now)) {
                log.warn("Lost wake lock while finalizing archive restore for '{}'; keeping archive '{}'",
                        tenantId, archivePath);
                store.releaseWake(tenantId, wakeToken);
                return WakeResult.IN_PROGRESS;
            }
            cacheSleeping(tenantId, false);
            log.info("Restored sleeping sandbox '{}' from archive '{}' (archive retained until {})",
                    tenantId, archivePath, deleteAfter);
            return WakeResult.RESTORED_FROM_ARCHIVE;
        } catch (Exception e) {
            log.error("Failed to restore sleeping sandbox '{}' from archive '{}'; archive kept intact: {}",
                    tenantId, archivePath, e.getMessage(), e);
            store.releaseWake(tenantId, wakeToken);
            return WakeResult.FAILED;
        } finally {
            heartbeat.cancel(false);
        }
    }

    private WakeResult rebuildFromProduction(String tenantId, String ownerUsername, String wakeToken, Instant now) {
        if (!isLinkedSandbox() || sandboxLink == null || backupRestorePort == null) {
            log.error("Cannot rebuild dropped sandbox '{}': production link or backup port unavailable", tenantId);
            store.releaseWake(tenantId, wakeToken);
            return WakeResult.FAILED;
        }
        String effectiveOwner = ownerUsername;
        if (effectiveOwner == null || effectiveOwner.isBlank()) {
            effectiveOwner = locations.getLocation(tenantId).map(TenantLocation::ownerUsername).orElse(null);
        }
        if (effectiveOwner == null || effectiveOwner.isBlank()) {
            log.error("Cannot rebuild dropped sandbox '{}': owner unknown", tenantId);
            store.releaseWake(tenantId, wakeToken);
            return WakeResult.FAILED;
        }
        Path tempBundle = null;
        ScheduledFuture<?> heartbeat = startWakeHeartbeat(tenantId, wakeToken);
        try {
            tempBundle = Files.createTempFile("fastbite-rebuild-" + tenantId + "-", ".zip");
            try (InputStream in = sandboxLink.streamProductionSetupBundle(
                    tenantId, effectiveOwner, SandboxLinkPort.DEFAULT_MAX_BUNDLE_BYTES);
                 OutputStream out = Files.newOutputStream(tempBundle)) {
                in.transferTo(out);
            }
            deletionPort.provisionTenantSchema(tenantId);
            if (!store.renewWake(tenantId, wakeToken, clock.instant().plus(WAKE_LEASE))) {
                log.warn("Lost wake lock before production rebuild import for '{}'; aborting rebuild", tenantId);
                store.releaseWake(tenantId, wakeToken);
                return WakeResult.IN_PROGRESS;
            }
            try (InputStream in = Files.newInputStream(tempBundle)) {
                backupRestorePort.importProductionBundle(tenantId, in);
            }
            String bundleHash = backupRestorePort.computeProductionBundleHash(tenantId);
            if (!store.markAwakeFromRebuild(tenantId, wakeToken, bundleHash, now)) {
                log.warn("Lost wake lock while finalizing production rebuild for '{}'", tenantId);
                store.releaseWake(tenantId, wakeToken);
                return WakeResult.IN_PROGRESS;
            }
            cacheSleeping(tenantId, false);
            log.info("Rebuilt dropped sandbox '{}' from production setup", tenantId);
            return WakeResult.REBUILT_FROM_PRODUCTION;
        } catch (Exception e) {
            log.error("Failed to rebuild dropped sandbox '{}' from production: {}", tenantId, e.getMessage(), e);
            store.releaseWake(tenantId, wakeToken);
            return WakeResult.FAILED;
        } finally {
            heartbeat.cancel(false);
            if (tempBundle != null) {
                try {
                    Files.deleteIfExists(tempBundle);
                } catch (IOException ignored) {
                }
            }
        }
    }

    public SandboxPruningSettings getSettings(String admin) {
        requireSandboxAdmin(admin);
        return store.loadSettings();
    }

    public List<SandboxPruningSettingsAudit> listAudit(String admin, int limit) {
        requireSandboxAdmin(admin);
        return store.listAudit(limit);
    }

    public SandboxPruningSettings updateSettings(
            Boolean requestedDryRun,
            boolean confirmLive,
            int idleWarnDays,
            int idleHideDays,
            int promoteWarn1Days,
            int promoteWarn2Days,
            int promoteDeadlineDays,
            int promoteHideGraceDays,
            int undoGraceDays,
            String admin) {
        requireSandboxAdmin(admin);
        SandboxPruningSettings current = store.loadSettings();
        return updateSettings(
                requestedDryRun,
                confirmLive,
                idleWarnDays,
                idleHideDays,
                promoteWarn1Days,
                promoteWarn2Days,
                promoteDeadlineDays,
                promoteHideGraceDays,
                undoGraceDays,
                current.liveIdleDays(),
                current.archiveRetentionMonths(),
                admin);
    }

    public SandboxPruningSettings updateSettings(
            Boolean requestedDryRun,
            boolean confirmLive,
            int idleWarnDays,
            int idleHideDays,
            int promoteWarn1Days,
            int promoteWarn2Days,
            int promoteDeadlineDays,
            int promoteHideGraceDays,
            int undoGraceDays,
            int liveIdleDays,
            int archiveRetentionMonths,
            String admin) {
        String cleanAdmin = requireSandboxAdmin(admin);
        validateSettings(idleWarnDays, idleHideDays, promoteWarn1Days, promoteWarn2Days,
                promoteDeadlineDays, promoteHideGraceDays, undoGraceDays, liveIdleDays, archiveRetentionMonths);
        SandboxPruningSettings current = store.loadSettings();
        // When live mode is locked by server config, force dry_run=true so admins can always save thresholds.
        // When unlocked, a missing dryRun parameter never changes dry_run, and switching to live requires confirmLive=true.
        boolean effectiveDryRun;
        if (!liveAllowed) {
            effectiveDryRun = true;
        } else {
            effectiveDryRun = requestedDryRun == null ? current.dryRun() : requestedDryRun;
            if (!effectiveDryRun && current.dryRun() && !confirmLive) {
                throw new LocalizedRejection(
                        "workspace.pruning.error.live_confirm_required",
                        "Explicit confirmation is required to switch sandbox pruning to live mode.");
            }
        }
        SandboxPruningSettings next = new SandboxPruningSettings(
                effectiveDryRun,
                idleWarnDays,
                idleHideDays,
                promoteWarn1Days,
                promoteWarn2Days,
                promoteDeadlineDays,
                promoteHideGraceDays,
                undoGraceDays,
                liveIdleDays,
                archiveRetentionMonths,
                cleanAdmin,
                clock.instant());
        String summary = buildChangeSummary(current, next);
        if (summary.isEmpty()) {
            return current;
        }
        SandboxPruningSettings saved = store.saveSettings(next, cleanAdmin, clock.instant(), summary);
        log.info("Platform admin '{}' updated sandbox pruning settings: {}", cleanAdmin, summary);
        return saved;
    }

    public List<LocationView> listLocationViews(String admin) {
        requireSandboxAdmin(admin);
        Instant now = clock.instant();
        SandboxPruningSettings settings = store.loadSettings();
        Map<String, SandboxPruningState> states = store.findAllStates();
        Map<String, Instant> createdMap = store.findAllLocationCreatedAt();
        List<TenantLocation> all = locations.getAllLocations().stream()
                .filter(loc -> loc != null && loc.tenantId() != null && !deletionPort.isProtectedTenant(loc.tenantId()))
                .sorted(Comparator.comparing(TenantLocation::tenantId))
                .toList();

        List<LocationView> rows = new ArrayList<>(all.size());
        for (TenantLocation loc : all) {
            String tenantId = loc.tenantId();
            String owner = loc.ownerUsername();
            Instant createdAt = createdMap.getOrDefault(tenantId, now);
            SandboxPruningState state = states.get(tenantId);
            Instant lastLoginAt = state == null ? null : state.lastLoginAt();
            boolean legalHold = adminExceptions != null && adminExceptions.isUnderLegalHold(tenantId, owner);
            boolean fullExempt = adminExceptions != null && adminExceptions.isPruningExempt(tenantId, owner);
            Integer customDays = resolveCustomPruningDays(tenantId, owner, settings);

            SandboxPruningStage stage;
            SandboxPruningAction nextAction;
            Instant nextActionAt;
            SandboxPruningAction dryRunWouldAction;
            Instant dryRunWouldAt;
            Instant lastEvaluatedAt;

            if (state != null && state.lastStage() != null) {
                stage = state.lastStage();
                nextAction = state.nextAction() == null ? SandboxPruningAction.NONE : state.nextAction();
                nextActionAt = state.nextActionAt();
                dryRunWouldAction = state.dryRunWouldAction();
                dryRunWouldAt = state.dryRunWouldAt();
                lastEvaluatedAt = state.lastEvaluatedAt();
            } else if (loc.isPendingDelete() || loc.isClosed()) {
                stage = SandboxPruningStage.HIDDEN;
                nextAction = SandboxPruningAction.NONE;
                nextActionAt = null;
                dryRunWouldAction = null;
                dryRunWouldAt = null;
                lastEvaluatedAt = null;
            } else if (fullExempt) {
                stage = SandboxPruningStage.EXEMPT;
                nextAction = SandboxPruningAction.NONE;
                nextActionAt = null;
                dryRunWouldAction = null;
                dryRunWouldAt = null;
                lastEvaluatedAt = null;
            } else {
                EffectiveThresholds thresholds = effectiveThresholds(tenantId, owner, settings);
                PlannedEvaluation plan = evaluate(createdAt, state, thresholds, now);
                stage = plan.stage();
                nextAction = plan.nextAction();
                nextActionAt = plan.nextActionAt();
                dryRunWouldAction = null;
                dryRunWouldAt = null;
                lastEvaluatedAt = null;
            }

            rows.add(new LocationView(
                    tenantId,
                    owner,
                    createdAt,
                    lastLoginAt,
                    stage,
                    nextAction,
                    nextActionAt,
                    legalHold,
                    fullExempt,
                    customDays,
                    dryRunWouldAction,
                    dryRunWouldAt,
                    lastEvaluatedAt,
                    state == null ? null : state.archiveExpiresAt(),
                    state != null && state.isSleeping()));
        }
        return rows;
    }

    public RunSummary runBatch() {
        return runBatch(DEFAULT_BATCH_SIZE, null);
    }

    public RunSummary runBatch(int batchSize) {
        return runBatch(batchSize, null);
    }

    public RunSummary runBatch(int batchSize, Instant deadline) {
        if (!environment.sandbox()) {
            return RunSummary.EMPTY;
        }
        int limit = Math.max(1, batchSize);
        Instant now = clock.instant();
        if (isDeadlineNear(deadline)) {
            return RunSummary.EMPTY;
        }
        SandboxPruningSettings settings = store.loadSettings();
        boolean effectiveDryRun = settings.dryRun() || !liveAllowed;
        int restoredCleaned = cleanupExpiredRestoredArchives(effectiveDryRun, now, limit, deadline);
        String claimToken = UUID.randomUUID().toString();
        List<String> claimedTenants = store.claimBatch(
                claimToken, now, now.plus(CLAIM_LEASE), now.minus(EVALUATION_COOLDOWN), limit);
        if (claimedTenants.isEmpty()) {
            return new RunSummary(0, 0, 0, 0, 0, 0, effectiveDryRun, 0, 0, restoredCleaned);
        }

        Map<String, TenantLocation> locationByTenant = new HashMap<>();
        for (TenantLocation loc : locations.getAllLocations()) {
            if (loc != null && loc.tenantId() != null) {
                locationByTenant.put(loc.tenantId(), loc);
            }
        }
        Map<String, Instant> createdMap = store.findAllLocationCreatedAt();

        int evaluated = 0;
        int emailsQueued = 0;
        int hidden = 0;
        int skippedPromoted = 0;
        int skippedExempt = 0;
        int skippedUnreachable = 0;
        int dropped = 0;
        int archived = 0;
        int archivesExpired = restoredCleaned;
        int consecutiveUnreachable = 0;

        for (int i = 0; i < claimedTenants.size(); i++) {
            if (isDeadlineNear(deadline)) {
                store.releaseClaims(claimedTenants.subList(i, claimedTenants.size()), claimToken);
                break;
            }
            String tenantId = claimedTenants.get(i);
            TenantLocation loc = locationByTenant.get(tenantId);
            if (loc == null || deletionPort.isProtectedTenant(tenantId)) {
                store.releaseClaim(tenantId, claimToken);
                continue;
            }

            evaluated++;
            try {
                SandboxPruningState existing = store.findState(tenantId).orElse(null);
                Instant createdAt = createdMap.getOrDefault(tenantId, now);

                if (loc.isPendingDelete() || loc.isClosed()) {
                    store.saveEvaluation(outcomeUpdate(tenantId,
                            SandboxPruningStage.HIDDEN, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                    continue;
                }

                // Never prune a sandbox location that has a production copy (or when production is unreachable / non-200).
                if (isLinkedSandbox()) {
                    if (sandboxLink == null) {
                        skippedUnreachable++;
                        consecutiveUnreachable++;
                        store.saveEvaluation(outcomeUpdate(tenantId,
                                SandboxPruningStage.SKIPPED_UNREACHABLE, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                        if (consecutiveUnreachable >= MAX_CONSECUTIVE_UNREACHABLE) {
                            store.releaseClaims(claimedTenants.subList(i + 1, claimedTenants.size()), claimToken);
                            break;
                        }
                        continue;
                    }
                    SandboxLinkPort.ProductionLocationStatus prodStatus;
                    try {
                        prodStatus = sandboxLink.fetchProductionLocationStatusForPruning(tenantId, loc.ownerUsername());
                        consecutiveUnreachable = 0;
                    } catch (RuntimeException e) {
                        log.warn("Skipping sandbox pruning for '{}': production unreachable ({})", tenantId, e.getMessage());
                        skippedUnreachable++;
                        consecutiveUnreachable++;
                        store.saveEvaluation(outcomeUpdate(tenantId,
                                SandboxPruningStage.SKIPPED_UNREACHABLE, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                        if (consecutiveUnreachable >= MAX_CONSECUTIVE_UNREACHABLE) {
                            store.releaseClaims(claimedTenants.subList(i + 1, claimedTenants.size()), claimToken);
                            break;
                        }
                        continue;
                    }
                    if (prodStatus == null) {
                        log.warn("Skipping sandbox pruning for '{}': production returned null status", tenantId);
                        skippedUnreachable++;
                        consecutiveUnreachable++;
                        store.saveEvaluation(outcomeUpdate(tenantId,
                                SandboxPruningStage.SKIPPED_UNREACHABLE, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                        if (consecutiveUnreachable >= MAX_CONSECUTIVE_UNREACHABLE) {
                            store.releaseClaims(claimedTenants.subList(i + 1, claimedTenants.size()), claimToken);
                            break;
                        }
                        continue;
                    }
                    if (prodStatus.legalHold() || prodStatus.pruningExempt()) {
                        skippedExempt++;
                        store.saveEvaluation(outcomeUpdate(tenantId,
                                SandboxPruningStage.EXEMPT, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                        continue;
                    }
                    if (prodStatus.exists()) {
                        if (prodStatus.closed()) {
                            store.saveEvaluation(outcomeUpdate(tenantId,
                                    SandboxPruningStage.HIDDEN, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                            continue;
                        }
                        LiveOutcome liveOutcome = handleLiveProductionSandbox(
                                tenantId, loc, existing, createdAt, settings, effectiveDryRun, now, deadline, claimToken);
                        emailsQueued += liveOutcome.emailsQueued();
                        skippedPromoted += liveOutcome.skippedPromoted();
                        skippedExempt += liveOutcome.skippedExempt();
                        dropped += liveOutcome.dropped();
                        archived += liveOutcome.archived();
                        archivesExpired += liveOutcome.archivesExpired();
                        continue;
                    }
                }

                if (adminExceptions != null && adminExceptions.isPruningExempt(tenantId, loc.ownerUsername())) {
                    skippedExempt++;
                    store.saveEvaluation(outcomeUpdate(tenantId,
                            SandboxPruningStage.EXEMPT, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                    continue;
                }

                EffectiveThresholds thresholds = effectiveThresholds(tenantId, loc.ownerUsername(), settings);
                PlannedEvaluation plan = evaluate(createdAt, existing, thresholds, now);

                if (effectiveDryRun) {
                    SandboxPruningAction wouldAction = plan.dueAction() != SandboxPruningAction.NONE
                            ? plan.dueAction()
                            : plan.nextAction();
                    Instant wouldAt = plan.dueAction() != SandboxPruningAction.NONE
                            ? now
                            : plan.nextActionAt();
                    store.saveEvaluation(outcomeUpdate(tenantId,
                            plan.stage(), plan.nextAction(), plan.nextActionAt(), wouldAction, wouldAt, now), claimToken);
                    continue;
                }

                // Live mode (dryRun == false)
                Instant newIdleWarnedAt = null;
                Instant newPromoteWarn1At = null;
                Instant newPromoteWarn2At = null;
                Instant newPromoteDeadlineAt = null;
                Instant newHiddenAt = null;
                SandboxPruningStage finalStage = plan.stage();
                SandboxPruningAction finalNextAction = plan.nextAction();
                Instant finalNextActionAt = plan.nextActionAt();

                int undoDays = adminExceptions != null
                        ? adminExceptions.effectiveUndoDays(tenantId, LocationLifecycleService.DEFAULT_UNDO_DAYS)
                        : LocationLifecycleService.DEFAULT_UNDO_DAYS;

                switch (plan.dueAction()) {
                    case HIDE_IDLE, HIDE_UNPROMOTED -> {
                        Instant eraseAfter = now.plus(undoDays, ChronoUnit.DAYS);
                        locations.markPendingDelete(tenantId, "sandbox-pruning", now, eraseAfter, null);
                        newHiddenAt = now;
                        hidden++;
                        finalStage = SandboxPruningStage.HIDDEN;
                        finalNextAction = SandboxPruningAction.NONE;
                        finalNextActionAt = null;
                        String hidePayload = "undo=" + undoDays + ";date=" + DATE_FMT.format(eraseAfter);
                        if (enqueueNotice(tenantId, PURPOSE_HIDDEN, hidePayload, now)) {
                            emailsQueued++;
                        }
                        log.info("Sandbox pruning hid location '{}' (reason={}, eraseAfter={})",
                                tenantId, plan.dueAction(), eraseAfter);
                    }
                    case SEND_IDLE_WARNING -> {
                        int idleGrace = Math.max(1, thresholds.idleHideDays() - thresholds.idleWarnDays());
                        Instant hideDate = now.plus(idleGrace, ChronoUnit.DAYS);
                        String payload = "days=" + thresholds.idleWarnDays()
                                + ";grace=" + idleGrace
                                + ";date=" + DATE_FMT.format(hideDate);
                        if (enqueueNotice(tenantId, PURPOSE_IDLE_WARN, payload, now)) {
                            newIdleWarnedAt = now;
                            emailsQueued++;
                            finalNextAction = SandboxPruningAction.HIDE_IDLE;
                            finalNextActionAt = hideDate;
                        }
                    }
                    case SEND_PROMOTE_REMINDER_1 -> {
                        Instant deadlineDate = createdAt.plus(thresholds.promoteDeadlineDays(), ChronoUnit.DAYS);
                        String payload = "days=" + thresholds.promoteWarn1Days()
                                + ";date=" + DATE_FMT.format(deadlineDate);
                        if (enqueueNotice(tenantId, PURPOSE_PROMOTE_WARN1, payload, now)) {
                            newPromoteWarn1At = now;
                            emailsQueued++;
                        }
                    }
                    case SEND_PROMOTE_REMINDER_2 -> {
                        Instant deadlineDate = createdAt.plus(thresholds.promoteDeadlineDays(), ChronoUnit.DAYS);
                        String payload = "days=" + thresholds.promoteWarn2Days()
                                + ";date=" + DATE_FMT.format(deadlineDate);
                        if (enqueueNotice(tenantId, PURPOSE_PROMOTE_WARN2, payload, now)) {
                            newPromoteWarn2At = now;
                            emailsQueued++;
                        }
                    }
                    case SEND_PROMOTE_DEADLINE -> {
                        Instant hideDate = now.plus(thresholds.promoteHideGraceDays(), ChronoUnit.DAYS);
                        String payload = "days=" + thresholds.promoteDeadlineDays()
                                + ";grace=" + thresholds.promoteHideGraceDays()
                                + ";undo=" + undoDays
                                + ";date=" + DATE_FMT.format(hideDate);
                        if (enqueueNotice(tenantId, PURPOSE_PROMOTE_DEADLINE, payload, now)) {
                            newPromoteDeadlineAt = now;
                            emailsQueued++;
                            finalNextAction = SandboxPruningAction.HIDE_UNPROMOTED;
                            finalNextActionAt = hideDate;
                        }
                    }
                    case NONE -> {
                        // Nothing due now.
                    }
                }

                store.saveEvaluation(new SandboxPruningStore.EvaluationUpdate(
                        tenantId,
                        newIdleWarnedAt,
                        newPromoteWarn1At,
                        newPromoteWarn2At,
                        newPromoteDeadlineAt,
                        newHiddenAt,
                        finalStage,
                        finalNextAction,
                        finalNextActionAt,
                        null,
                        null,
                        now), claimToken);
            } catch (RuntimeException e) {
                log.warn("Sandbox pruning failed for location '{}': {}", tenantId, e.getMessage());
                store.releaseClaim(tenantId, claimToken);
            }
        }

        return new RunSummary(
                evaluated, emailsQueued, hidden, skippedPromoted, skippedExempt, skippedUnreachable,
                effectiveDryRun, dropped, archived, archivesExpired);
    }

    private record LiveOutcome(
            int emailsQueued,
            int skippedPromoted,
            int skippedExempt,
            int dropped,
            int archived,
            int archivesExpired) {
        static final LiveOutcome NONE = new LiveOutcome(0, 0, 0, 0, 0, 0);
    }

    private int cleanupExpiredRestoredArchives(boolean effectiveDryRun, Instant now, int limit, Instant deadline) {
        if (effectiveDryRun || archiveStorage == null || isDeadlineNear(deadline)) {
            return 0;
        }
        int cleaned = 0;
        for (SandboxPruningStore.RestoredArchiveCleanup item : store.findExpiredRestoredArchives(now, limit)) {
            if (isDeadlineNear(deadline)) {
                break;
            }
            try {
                archiveStorage.deleteArchive(item.archivePath());
                store.clearRestoredArchive(item.tenantId(), item.archivePath());
                cleaned++;
                log.info("Deleted restored sandbox archive '{}' for '{}' after 7-day grace window",
                        item.archivePath(), item.tenantId());
            } catch (NoSuchFileException | FileNotFoundException alreadyMissing) {
                store.clearRestoredArchive(item.tenantId(), item.archivePath());
                cleaned++;
                log.info("Restored sandbox archive '{}' for '{}' was already missing; cleared metadata",
                        item.archivePath(), item.tenantId());
            } catch (IOException | RuntimeException e) {
                log.warn("Could not delete restored sandbox archive '{}' for '{}': {}",
                        item.archivePath(), item.tenantId(), e.getMessage());
            }
        }
        return cleaned;
    }

    private LiveOutcome handleLiveProductionSandbox(
            String tenantId,
            TenantLocation loc,
            SandboxPruningState existing,
            Instant createdAt,
            SandboxPruningSettings settings,
            boolean effectiveDryRun,
            Instant now,
            Instant deadline,
            String claimToken) {
        // 1. Check LEGAL_HOLD / PRUNING_EXEMPT BEFORE archive expiry so held archives are never deleted.
        boolean underLegalHold = adminExceptions != null
                && adminExceptions.isUnderLegalHold(tenantId, loc.ownerUsername());
        boolean pruningExempt = adminExceptions != null
                && adminExceptions.isPruningExempt(tenantId, loc.ownerUsername());
        if (underLegalHold || pruningExempt) {
            store.saveEvaluation(outcomeUpdate(tenantId,
                    SandboxPruningStage.EXEMPT, SandboxPruningAction.NONE, null, null, null, now), claimToken);
            return new LiveOutcome(0, 0, 1, 0, 0, 0);
        }

        // 2. Already archived: check retention expiry in the same job.
        if (existing != null && existing.isArchived()) {
            Instant expiresAt = existing.archiveExpiresAt();
            if (expiresAt != null && !now.isBefore(expiresAt)) {
                if (effectiveDryRun) {
                    store.saveEvaluation(outcomeUpdate(tenantId,
                            SandboxPruningStage.ARCHIVED,
                            SandboxPruningAction.EXPIRE_ARCHIVE,
                            expiresAt,
                            SandboxPruningAction.EXPIRE_ARCHIVE,
                            now,
                            now), claimToken);
                    return LiveOutcome.NONE;
                }
                if (archiveStorage == null) {
                    log.error("Cannot expire sandbox archive for '{}': archive storage unavailable", tenantId);
                    store.releaseClaim(tenantId, claimToken);
                    return LiveOutcome.NONE;
                }
                // Commit archive expiry FIRST while holding claim_token (and rejecting if lease expired or an active wake holds the row).
                Instant commitNow = clock.instant();
                boolean expiredCommitted = store.markArchiveExpired(
                        tenantId, existing.droppedAt() != null ? existing.droppedAt() : commitNow, commitNow, claimToken);
                if (!expiredCommitted) {
                    log.info("Skipped sandbox archive expiry for '{}': claim lost or active wake in progress", tenantId);
                    store.releaseClaim(tenantId, claimToken);
                    return LiveOutcome.NONE;
                }
                try {
                    archiveStorage.deleteArchive(existing.archivePath());
                    log.info("Expired and deleted sandbox archive '{}' for location '{}'", existing.archivePath(), tenantId);
                    return new LiveOutcome(0, 0, 0, 0, 0, 1);
                } catch (NoSuchFileException | FileNotFoundException alreadyMissing) {
                    log.info("Expired sandbox archive '{}' for '{}' was already missing", existing.archivePath(), tenantId);
                    return new LiveOutcome(0, 0, 0, 0, 0, 1);
                } catch (IOException e) {
                    log.error("Failed to delete expired sandbox archive '{}' for '{}': {}",
                            existing.archivePath(), tenantId, e.getMessage());
                    return LiveOutcome.NONE;
                } finally {
                    store.releaseClaim(tenantId, claimToken);
                }
            }
            store.saveEvaluation(outcomeUpdate(tenantId,
                    SandboxPruningStage.ARCHIVED,
                    SandboxPruningAction.EXPIRE_ARCHIVE,
                    expiresAt,
                    effectiveDryRun ? SandboxPruningAction.EXPIRE_ARCHIVE : null,
                    effectiveDryRun ? expiresAt : null,
                    now), claimToken);
            return LiveOutcome.NONE;
        }

        // 3. Already dropped (waiting for next open to rebuild from production).
        if (existing != null && existing.droppedAt() != null) {
            store.saveEvaluation(outcomeUpdate(tenantId,
                    SandboxPruningStage.LIVE_IDLE_DROP,
                    SandboxPruningAction.NONE,
                    null,
                    null,
                    null,
                    now), claimToken);
            return LiveOutcome.NONE;
        }

        // 4. Flush in-memory activity cache and re-read latest DB state before deciding drop/archive.
        recentActivity.remove(tenantId);
        SandboxPruningState fresh = store.findState(tenantId).orElse(existing);
        Instant observedLastLoginAt = fresh == null ? null : fresh.lastLoginAt();

        int effectiveLiveIdleDays = adminExceptions != null
                ? adminExceptions.effectivePruningDays(tenantId, loc.ownerUsername(), settings.liveIdleDays())
                        .orElse(settings.liveIdleDays())
                : settings.liveIdleDays();
        Instant lastActivity = (observedLastLoginAt != null && observedLastLoginAt.isAfter(createdAt))
                ? observedLastLoginAt
                : createdAt;
        Instant liveIdleDueAt = lastActivity.plus(effectiveLiveIdleDays, ChronoUnit.DAYS);

        if (now.isBefore(liveIdleDueAt)) {
            store.saveEvaluation(outcomeUpdate(tenantId,
                    SandboxPruningStage.PROMOTED, SandboxPruningAction.NONE, liveIdleDueAt, null, null, now), claimToken);
            return new LiveOutcome(0, 1, 0, 0, 0, 0);
        }

        // 5. Idle >= liveIdleDays: decide DROP (nothing unpromoted) vs ARCHIVE (unpromoted changes or unknown).
        boolean unpromotedChanges = hasUnpromotedChanges(tenantId, fresh);

        if (!unpromotedChanges) {
            if (effectiveDryRun) {
                store.saveEvaluation(outcomeUpdate(tenantId,
                        SandboxPruningStage.LIVE_IDLE_DROP,
                        SandboxPruningAction.DROP_LIVE_IDLE,
                        liveIdleDueAt,
                        SandboxPruningAction.DROP_LIVE_IDLE,
                        now,
                        now), claimToken);
                return LiveOutcome.NONE;
            }
            Instant previousNotifiedAt = fresh != null ? fresh.liveNotifiedAt() : null;
            Instant commitNow = clock.instant();
            Instant targetNotifiedAt = previousNotifiedAt != null ? previousNotifiedAt : commitNow;
            // Commit DB state FIRST while keeping claim_token set (and requiring an active lease) so no wake can slip in before drop finishes.
            boolean committed = store.markLiveDropped(
                    tenantId, observedLastLoginAt, commitNow, targetNotifiedAt, commitNow, claimToken);
            if (!committed) {
                log.info("Aborted live sandbox drop for '{}': claim lost or concurrent login detected", tenantId);
                store.releaseClaim(tenantId, claimToken);
                return LiveOutcome.NONE;
            }
            try {
                deletionPort.dropTenantDataKeepMapping(tenantId);
                cacheSleeping(tenantId, true);
            } finally {
                store.releaseClaim(tenantId, claimToken);
            }
            int queued = 0;
            if (previousNotifiedAt == null && enqueueNotice(tenantId, PURPOSE_LIVE_DROPPED, "days=" + effectiveLiveIdleDays, now)) {
                queued = 1;
            }
            log.info("Dropped idle live-restaurant sandbox '{}' (no unpromoted changes; will rebuild from production on next open)",
                    tenantId);
            return new LiveOutcome(queued, 0, 0, 1, 0, 0);
        }

        // Unpromoted changes (or unknown) -> ARCHIVE (safe side).
        if (effectiveDryRun) {
            store.saveEvaluation(outcomeUpdate(tenantId,
                    SandboxPruningStage.LIVE_IDLE_ARCHIVE,
                    SandboxPruningAction.ARCHIVE_LIVE_IDLE,
                    liveIdleDueAt,
                    SandboxPruningAction.ARCHIVE_LIVE_IDLE,
                    now,
                    now), claimToken);
            return LiveOutcome.NONE;
        }

        // Per-tenant deadline budget check: skip archiving if remaining time is too short so next run picks it up.
        if (deadline != null && clock.instant().plus(ARCHIVE_TENANT_BUDGET).isAfter(deadline)) {
            log.info("Skipping archive for '{}' in this run: insufficient remaining deadline budget; will retry next run",
                    tenantId);
            store.releaseClaim(tenantId, claimToken);
            return LiveOutcome.NONE;
        }

        if (archiveStorage == null || backupRestorePort == null) {
            log.error("Cannot archive idle live sandbox '{}': archive storage or backup port unavailable; keeping live copy intact",
                    tenantId);
            store.releaseClaim(tenantId, claimToken);
            return LiveOutcome.NONE;
        }

        SandboxArchiveStoragePort.StoredArchive stored;
        try {
            stored = archiveStorage.writeAndVerify(tenantId, out -> backupRestorePort.exportBackup(tenantId, out));
        } catch (IOException | RuntimeException e) {
            log.error("Archive write or read-back verification failed for '{}'; keeping live sandbox copy intact: {}",
                    tenantId, e.getMessage());
            store.releaseClaim(tenantId, claimToken);
            return LiveOutcome.NONE;
        }

        Instant commitNow = clock.instant();
        Instant archiveExpiresAt = ZonedDateTime.ofInstant(commitNow, ZoneOffset.UTC)
                .plusMonths(settings.archiveRetentionMonths())
                .toInstant();
        Instant previousNotifiedAt = fresh != null ? fresh.liveNotifiedAt() : null;
        Instant targetNotifiedAt = previousNotifiedAt != null ? previousNotifiedAt : commitNow;
        // Commit archive metadata + dropped_at FIRST while keeping claim_token set (and requiring an active lease) so no wake can slip in before drop!
        boolean committed = store.markLiveArchived(
                tenantId,
                observedLastLoginAt,
                commitNow,
                archiveExpiresAt,
                stored.relativePath(),
                stored.sizeBytes(),
                stored.sha256(),
                commitNow,
                targetNotifiedAt,
                commitNow,
                claimToken);
        if (!committed) {
            log.info("Aborted live sandbox archive for '{}': claim lost or concurrent login detected; deleting new archive '{}'",
                    tenantId, stored.relativePath());
            deleteArchiveQuietly(stored.relativePath(), tenantId);
            store.releaseClaim(tenantId, claimToken);
            return LiveOutcome.NONE;
        }

        try {
            deletionPort.dropTenantDataKeepMapping(tenantId);
            cacheSleeping(tenantId, true);
        } finally {
            store.releaseClaim(tenantId, claimToken);
        }
        int queued = 0;
        String payload = "days=" + effectiveLiveIdleDays
                + ";months=" + settings.archiveRetentionMonths()
                + ";date=" + DATE_FMT.format(archiveExpiresAt);
        if (previousNotifiedAt == null && enqueueNotice(tenantId, PURPOSE_LIVE_ARCHIVED, payload, now)) {
            queued = 1;
        }
        log.info("Archived idle live-restaurant sandbox '{}' to '{}' ({} bytes, expires {})",
                tenantId, stored.relativePath(), stored.sizeBytes(), archiveExpiresAt);
        return new LiveOutcome(queued, 0, 0, 0, 1, 0);
    }

    /**
     * Returns {@code false} ONLY when we have both a recorded last-promoted bundle hash and a
     * matching current sandbox bundle hash. Unknown or unreadable state always counts as changed
     * so we archive on the safe side.
     */
    boolean hasUnpromotedChanges(String tenantId, SandboxPruningState existing) {
        if (existing == null || existing.lastPromotedBundleHash() == null || existing.lastPromotedBundleHash().isBlank()) {
            return true;
        }
        if (deletionPort != null) {
            try {
                if (deletionPort.hasNonOwnerStaff(tenantId)) {
                    return true;
                }
            } catch (RuntimeException e) {
                log.warn("Could not check sandbox staff for '{}'; treating as unpromoted changes: {}", tenantId, e.getMessage());
                return true;
            }
        }
        if (backupRestorePort == null) {
            return true;
        }
        try {
            String currentHash = backupRestorePort.computeProductionBundleHash(tenantId);
            if (currentHash == null || currentHash.isBlank()) {
                return true;
            }
            return !currentHash.equalsIgnoreCase(existing.lastPromotedBundleHash().strip());
        } catch (RuntimeException e) {
            log.warn("Could not compute bundle hash for '{}'; treating as unpromoted changes: {}", tenantId, e.getMessage());
            return true;
        }
    }

    private boolean enqueueNotice(String tenantId, String purpose, String payload, Instant now) {
        return mailOutbox != null && mailOutbox.enqueueSandboxPruningNotice(tenantId, purpose, payload, now);
    }

    private boolean isDeadlineNear(Instant deadline) {
        return deadline != null && !clock.instant().isBefore(deadline.minusSeconds(5));
    }

    private PlannedEvaluation evaluate(
            Instant createdAt,
            SandboxPruningState existing,
            EffectiveThresholds t,
            Instant now) {
        Instant lastLogin = existing == null ? null : existing.lastLoginAt();
        Instant lastActivity = (lastLogin != null && lastLogin.isAfter(createdAt)) ? lastLogin : createdAt;
        Instant lastUndone = existing == null ? null : existing.lastUndoneAt();
        Instant undoGraceUntil = lastUndone == null ? null : lastUndone.plus(t.undoGraceDays(), ChronoUnit.DAYS);
        boolean inUndoGrace = undoGraceUntil != null && now.isBefore(undoGraceUntil);

        int idleGraceDays = Math.max(1, t.idleHideDays() - t.idleWarnDays());
        Instant idleWarnAt = lastActivity.plus(t.idleWarnDays(), ChronoUnit.DAYS);
        Instant idleWarnedAt = existing == null ? null : existing.idleWarnedAt();
        boolean validIdleWarnSent = idleWarnedAt != null && !idleWarnedAt.isBefore(lastActivity);
        Instant idleHideEligibleAt = validIdleWarnSent
                ? maxInstant(idleWarnedAt.plus(idleGraceDays, ChronoUnit.DAYS), undoGraceUntil)
                : maxInstant(lastActivity.plus(t.idleHideDays(), ChronoUnit.DAYS), undoGraceUntil);

        Instant promoteWarn1At = createdAt.plus(t.promoteWarn1Days(), ChronoUnit.DAYS);
        Instant promoteWarn2At = createdAt.plus(t.promoteWarn2Days(), ChronoUnit.DAYS);
        Instant promoteDeadlineAt = createdAt.plus(t.promoteDeadlineDays(), ChronoUnit.DAYS);
        Instant promoteDeadlineNotifiedAt = existing == null ? null : existing.promoteDeadlineNotifiedAt();
        // After an undo, require a fresh deadline notice once the undo grace elapses before hiding again.
        boolean validPromoteDeadlineNotified = promoteDeadlineNotifiedAt != null
                && (lastUndone == null || !promoteDeadlineNotifiedAt.isBefore(lastUndone));
        Instant promoteHideEligibleAt = validPromoteDeadlineNotified
                ? maxInstant(promoteDeadlineNotifiedAt.plus(t.promoteHideGraceDays(), ChronoUnit.DAYS), undoGraceUntil)
                : maxInstant(promoteDeadlineAt.plus(t.promoteHideGraceDays(), ChronoUnit.DAYS), undoGraceUntil);

        // 1. Hide due ONLY when the required prior warning was actually sent AND grace (including undo grace) has elapsed!
        if (!inUndoGrace && validIdleWarnSent && !now.isBefore(idleHideEligibleAt)) {
            return new PlannedEvaluation(
                    SandboxPruningStage.IDLE_HIDE_DUE,
                    SandboxPruningAction.HIDE_IDLE,
                    SandboxPruningAction.HIDE_IDLE,
                    idleHideEligibleAt);
        }
        if (!inUndoGrace && validPromoteDeadlineNotified && !now.isBefore(promoteHideEligibleAt)) {
            return new PlannedEvaluation(
                    SandboxPruningStage.PROMOTE_HIDE_DUE,
                    SandboxPruningAction.HIDE_UNPROMOTED,
                    SandboxPruningAction.HIDE_UNPROMOTED,
                    promoteHideEligibleAt);
        }

        // 2. Determine current stage & due email notice (most urgent first; never hide without warning)
        boolean p1Sent = existing != null && existing.promoteWarn1At() != null;
        boolean p2Sent = existing != null && existing.promoteWarn2At() != null;

        SandboxPruningStage stage = SandboxPruningStage.ACTIVE;
        SandboxPruningAction dueAction = SandboxPruningAction.NONE;

        if (!now.isBefore(promoteDeadlineAt)) {
            stage = SandboxPruningStage.PROMOTE_DEADLINE;
            if (!validPromoteDeadlineNotified && !inUndoGrace) {
                dueAction = SandboxPruningAction.SEND_PROMOTE_DEADLINE;
            }
        } else if (!now.isBefore(promoteWarn2At)) {
            stage = SandboxPruningStage.PROMOTE_REMINDER_2;
            if (!p2Sent) {
                dueAction = SandboxPruningAction.SEND_PROMOTE_REMINDER_2;
            }
        } else if (!now.isBefore(promoteWarn1At)) {
            stage = SandboxPruningStage.PROMOTE_REMINDER_1;
            if (!p1Sent) {
                dueAction = SandboxPruningAction.SEND_PROMOTE_REMINDER_1;
            }
        }

        if (!now.isBefore(idleWarnAt)) {
            if (stage == SandboxPruningStage.ACTIVE) {
                stage = SandboxPruningStage.IDLE_WARNING;
            }
            if (dueAction == SandboxPruningAction.NONE && !validIdleWarnSent && !inUndoGrace) {
                dueAction = SandboxPruningAction.SEND_IDLE_WARNING;
            }
        }

        // 3. Determine earliest upcoming milestone (idle vs promote)
        SandboxPruningAction nextIdleAction;
        Instant nextIdleTime;
        if (!validIdleWarnSent) {
            if (now.isBefore(idleWarnAt)) {
                nextIdleAction = SandboxPruningAction.SEND_IDLE_WARNING;
                nextIdleTime = idleWarnAt;
            } else if (inUndoGrace) {
                nextIdleAction = SandboxPruningAction.SEND_IDLE_WARNING;
                nextIdleTime = undoGraceUntil;
            } else {
                nextIdleAction = SandboxPruningAction.HIDE_IDLE;
                nextIdleTime = now.plus(idleGraceDays, ChronoUnit.DAYS);
            }
        } else {
            nextIdleAction = SandboxPruningAction.HIDE_IDLE;
            nextIdleTime = idleHideEligibleAt;
        }

        SandboxPruningAction nextPromoteAction;
        Instant nextPromoteTime;
        if (now.isBefore(promoteWarn1At)) {
            nextPromoteAction = SandboxPruningAction.SEND_PROMOTE_REMINDER_1;
            nextPromoteTime = promoteWarn1At;
        } else if (now.isBefore(promoteWarn2At)) {
            nextPromoteAction = SandboxPruningAction.SEND_PROMOTE_REMINDER_2;
            nextPromoteTime = promoteWarn2At;
        } else if (now.isBefore(promoteDeadlineAt)) {
            nextPromoteAction = SandboxPruningAction.SEND_PROMOTE_DEADLINE;
            nextPromoteTime = promoteDeadlineAt;
        } else if (!validPromoteDeadlineNotified) {
            if (inUndoGrace) {
                nextPromoteAction = SandboxPruningAction.SEND_PROMOTE_DEADLINE;
                nextPromoteTime = undoGraceUntil;
            } else {
                nextPromoteAction = SandboxPruningAction.HIDE_UNPROMOTED;
                nextPromoteTime = now.plus(t.promoteHideGraceDays(), ChronoUnit.DAYS);
            }
        } else {
            nextPromoteAction = SandboxPruningAction.HIDE_UNPROMOTED;
            nextPromoteTime = promoteHideEligibleAt;
        }

        SandboxPruningAction nextAction;
        Instant nextActionAt;
        if (!nextPromoteTime.isBefore(nextIdleTime)) {
            nextAction = nextIdleAction;
            nextActionAt = nextIdleTime;
        } else {
            nextAction = nextPromoteAction;
            nextActionAt = nextPromoteTime;
        }

        return new PlannedEvaluation(stage, dueAction, nextAction, nextActionAt);
    }

    private static Instant maxInstant(Instant a, Instant b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.isAfter(b) ? a : b;
    }

    private EffectiveThresholds effectiveThresholds(String tenantId, String ownerUsername, SandboxPruningSettings settings) {
        if (adminExceptions == null) {
            return new EffectiveThresholds(
                    settings.idleWarnDays(),
                    settings.idleHideDays(),
                    settings.promoteWarn1Days(),
                    settings.promoteWarn2Days(),
                    settings.promoteDeadlineDays(),
                    settings.promoteHideGraceDays(),
                    settings.undoGraceDays());
        }
        int effIdleHide = adminExceptions.effectivePruningDays(tenantId, ownerUsername, settings.idleHideDays())
                .orElse(settings.idleHideDays());
        int idleGap = settings.idleHideDays() - settings.idleWarnDays();
        int effIdleWarn = Math.max(settings.idleWarnDays(), effIdleHide - idleGap);

        int effPromoteDeadline = adminExceptions.effectivePruningDays(tenantId, ownerUsername, settings.promoteDeadlineDays())
                .orElse(settings.promoteDeadlineDays());
        int promoteDelta = effPromoteDeadline - settings.promoteDeadlineDays();
        int effPromoteWarn1 = settings.promoteWarn1Days() + promoteDelta;
        int effPromoteWarn2 = settings.promoteWarn2Days() + promoteDelta;

        return new EffectiveThresholds(
                effIdleWarn,
                effIdleHide,
                effPromoteWarn1,
                effPromoteWarn2,
                effPromoteDeadline,
                settings.promoteHideGraceDays(),
                settings.undoGraceDays());
    }

    private Integer resolveCustomPruningDays(String tenantId, String ownerUsername, SandboxPruningSettings settings) {
        if (adminExceptions == null || adminExceptions.isPruningExempt(tenantId, ownerUsername)) {
            return null;
        }
        OptionalInt eff = adminExceptions.effectivePruningDays(tenantId, ownerUsername, settings.idleHideDays());
        if (eff.isPresent() && eff.getAsInt() > settings.idleHideDays()) {
            return eff.getAsInt();
        }
        return null;
    }

    private static SandboxPruningStore.EvaluationUpdate outcomeUpdate(
            String tenantId,
            SandboxPruningStage stage,
            SandboxPruningAction nextAction,
            Instant nextActionAt,
            SandboxPruningAction dryRunWouldAction,
            Instant dryRunWouldAt,
            Instant now) {
        return new SandboxPruningStore.EvaluationUpdate(
                tenantId, null, null, null, null, null,
                stage, nextAction, nextActionAt, dryRunWouldAction, dryRunWouldAt, now);
    }

    private void rememberActivity(String tenantId, Instant now) {
        if (recentActivity.size() >= MAX_THROTTLE_ENTRIES) {
            recentActivity.clear();
        }
        recentActivity.put(tenantId, now);
    }

    private boolean isLinkedSandbox() {
        return link != null && link.linkedSandbox();
    }

    private String requireSandboxAdmin(String admin) {
        if (!environment.sandbox()) {
            throw new IllegalStateException("Sandbox pruning is only available in the sandbox environment.");
        }
        if (admin == null || admin.isBlank() || !admins.isAdmin(admin)) {
            throw new IllegalArgumentException("Only a platform administrator may manage sandbox pruning.");
        }
        return admin.strip();
    }

    private static void validateSettings(
            int idleWarnDays,
            int idleHideDays,
            int promoteWarn1Days,
            int promoteWarn2Days,
            int promoteDeadlineDays,
            int promoteHideGraceDays,
            int undoGraceDays,
            int liveIdleDays,
            int archiveRetentionMonths) {
        requirePositiveRange(idleWarnDays);
        requirePositiveRange(idleHideDays);
        requirePositiveRange(promoteWarn1Days);
        requirePositiveRange(promoteWarn2Days);
        requirePositiveRange(promoteDeadlineDays);
        requirePositiveRange(promoteHideGraceDays);
        requirePositiveRange(undoGraceDays);
        requirePositiveRange(liveIdleDays);
        if (archiveRetentionMonths < 1 || archiveRetentionMonths > MAX_RETENTION_MONTHS) {
            throw new LocalizedRejection(
                    "workspace.pruning.error.months_range",
                    "Archive retention months must be between 1 and " + MAX_RETENTION_MONTHS + ".",
                    MAX_RETENTION_MONTHS);
        }
        if (idleWarnDays >= idleHideDays) {
            throw new LocalizedRejection(
                    "workspace.pruning.error.idle_order",
                    "Idle warning days must be strictly less than idle hide days.");
        }
        if (promoteWarn1Days >= promoteWarn2Days) {
            throw new LocalizedRejection(
                    "workspace.pruning.error.promote_warn_order",
                    "First promotion reminder must be strictly less than second reminder.");
        }
        if (promoteWarn2Days >= promoteDeadlineDays) {
            throw new LocalizedRejection(
                    "workspace.pruning.error.promote_deadline_order",
                    "Second promotion reminder must be strictly less than promotion deadline.");
        }
    }

    private static void requirePositiveRange(int value) {
        if (value < 1 || value > MAX_DAYS) {
            throw new LocalizedRejection(
                    "workspace.pruning.error.days_range",
                    "Days must be between 1 and " + MAX_DAYS + ".",
                    MAX_DAYS);
        }
    }

    private static String buildChangeSummary(SandboxPruningSettings before, SandboxPruningSettings after) {
        List<String> changes = new ArrayList<>();
        if (before.dryRun() != after.dryRun()) {
            changes.add("dryRun: " + before.dryRun() + " -> " + after.dryRun());
        }
        if (before.idleWarnDays() != after.idleWarnDays()) {
            changes.add("idleWarnDays: " + before.idleWarnDays() + " -> " + after.idleWarnDays());
        }
        if (before.idleHideDays() != after.idleHideDays()) {
            changes.add("idleHideDays: " + before.idleHideDays() + " -> " + after.idleHideDays());
        }
        if (before.promoteWarn1Days() != after.promoteWarn1Days()) {
            changes.add("promoteWarn1Days: " + before.promoteWarn1Days() + " -> " + after.promoteWarn1Days());
        }
        if (before.promoteWarn2Days() != after.promoteWarn2Days()) {
            changes.add("promoteWarn2Days: " + before.promoteWarn2Days() + " -> " + after.promoteWarn2Days());
        }
        if (before.promoteDeadlineDays() != after.promoteDeadlineDays()) {
            changes.add("promoteDeadlineDays: " + before.promoteDeadlineDays() + " -> " + after.promoteDeadlineDays());
        }
        if (before.promoteHideGraceDays() != after.promoteHideGraceDays()) {
            changes.add("promoteHideGraceDays: " + before.promoteHideGraceDays() + " -> " + after.promoteHideGraceDays());
        }
        if (before.undoGraceDays() != after.undoGraceDays()) {
            changes.add("undoGraceDays: " + before.undoGraceDays() + " -> " + after.undoGraceDays());
        }
        if (before.liveIdleDays() != after.liveIdleDays()) {
            changes.add("liveIdleDays: " + before.liveIdleDays() + " -> " + after.liveIdleDays());
        }
        if (before.archiveRetentionMonths() != after.archiveRetentionMonths()) {
            changes.add("archiveRetentionMonths: " + before.archiveRetentionMonths() + " -> " + after.archiveRetentionMonths());
        }
        return String.join("; ", changes);
    }
}
