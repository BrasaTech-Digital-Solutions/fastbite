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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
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
    public static final Duration EVALUATION_COOLDOWN = Duration.ofHours(6);
    public static final Duration ACTIVITY_THROTTLE = Duration.ofHours(24);
    public static final int DEFAULT_BATCH_SIZE = 20;
    public static final int MAX_CONSECUTIVE_UNREACHABLE = 2;
    public static final int MAX_DAYS = 3650;
    private static final int MAX_THROTTLE_ENTRIES = 10_000;
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy")
            .withZone(ZoneId.of("Europe/Madrid"));

    public static final String PURPOSE_IDLE_WARN = "SANDBOX_PRUNE_IDLE_WARN";
    public static final String PURPOSE_PROMOTE_WARN1 = "SANDBOX_PRUNE_PROMOTE_WARN1";
    public static final String PURPOSE_PROMOTE_WARN2 = "SANDBOX_PRUNE_PROMOTE_WARN2";
    public static final String PURPOSE_PROMOTE_DEADLINE = "SANDBOX_PRUNE_PROMOTE_DEADLINE";
    public static final String PURPOSE_HIDDEN = "SANDBOX_PRUNE_HIDDEN";

    public record RunSummary(
            int evaluated,
            int emailsQueued,
            int hidden,
            int skippedPromoted,
            int skippedExempt,
            int skippedUnreachable,
            boolean dryRun) {
        public static final RunSummary EMPTY = new RunSummary(0, 0, 0, 0, 0, 0, true);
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
            Instant lastEvaluatedAt) {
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
    private final ConcurrentHashMap<String, Instant> recentActivity = new ConcurrentHashMap<>();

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
            @Value("${fastbite.sandbox.pruning.live-allowed:false}") boolean liveAllowed) {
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
                environment, link, sandboxLink, admins, clock, false);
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
        try {
            store.deleteState(clean);
        } catch (RuntimeException e) {
            log.warn("Could not delete sandbox pruning state for '{}': {}", clean, e.getMessage());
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
        String cleanAdmin = requireSandboxAdmin(admin);
        validateSettings(idleWarnDays, idleHideDays, promoteWarn1Days, promoteWarn2Days,
                promoteDeadlineDays, promoteHideGraceDays, undoGraceDays);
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
                    lastEvaluatedAt));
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
        String claimToken = UUID.randomUUID().toString();
        List<String> claimedTenants = store.claimBatch(
                claimToken, now, now.plus(CLAIM_LEASE), now.minus(EVALUATION_COOLDOWN), limit);
        if (claimedTenants.isEmpty()) {
            return new RunSummary(0, 0, 0, 0, 0, 0, effectiveDryRun);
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
                    if (prodStatus.exists()) {
                        skippedPromoted++;
                        store.saveEvaluation(outcomeUpdate(tenantId,
                                SandboxPruningStage.PROMOTED, SandboxPruningAction.NONE, null, null, null, now), claimToken);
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

        return new RunSummary(evaluated, emailsQueued, hidden, skippedPromoted, skippedExempt, skippedUnreachable, effectiveDryRun);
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
            int undoGraceDays) {
        requirePositiveRange(idleWarnDays);
        requirePositiveRange(idleHideDays);
        requirePositiveRange(promoteWarn1Days);
        requirePositiveRange(promoteWarn2Days);
        requirePositiveRange(promoteDeadlineDays);
        requirePositiveRange(promoteHideGraceDays);
        requirePositiveRange(undoGraceDays);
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
        return String.join("; ", changes);
    }
}
