package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.application.mail.AccountMailOutboxPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxLinkPort;
import es.brasatech.fastbite.domain.tenant.SandboxPruningAction;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettings;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettingsAudit;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * Evaluates and prunes never-promoted sandbox locations according to DB-backed settings and
 * per-owner/per-location admin exceptions.
 * <p>
 * Sandbox-only: never runs in production, never touches promoted locations (or locations when
 * production is unreachable in linked mode), and defaults to global dry-run mode.
 */
@Service
public class SandboxPruningService {

    private static final Logger log = LoggerFactory.getLogger(SandboxPruningService.class);

    public static final Duration CLAIM_LEASE = Duration.ofMinutes(15);
    public static final int DEFAULT_BATCH_SIZE = 20;
    public static final int MAX_DAYS = 3650;

    public static final String PURPOSE_IDLE_WARN = "SANDBOX_PRUNE_IDLE_WARN";
    public static final String PURPOSE_PROMOTE_WARN1 = "SANDBOX_PRUNE_PROMOTE_WARN1";
    public static final String PURPOSE_PROMOTE_WARN2 = "SANDBOX_PRUNE_PROMOTE_WARN2";
    public static final String PURPOSE_PROMOTE_DEADLINE = "SANDBOX_PRUNE_PROMOTE_DEADLINE";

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
            int promoteHideDays) {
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
            @Autowired(required = false) Clock clock) {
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
    }

    public boolean isAvailable() {
        return environment.sandbox();
    }

    public void recordTenantLogin(String tenantId) {
        if (!environment.sandbox() || tenantId == null || tenantId.isBlank()) {
            return;
        }
        try {
            store.recordLogin(tenantId.strip(), clock.instant());
        } catch (RuntimeException e) {
            log.warn("Could not record sandbox login for location '{}': {}", tenantId, e.getMessage());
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
                }
            }
        } catch (RuntimeException e) {
            log.warn("Could not record sandbox login for owner '{}': {}", ownerUsername, e.getMessage());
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
            boolean dryRun,
            int idleWarnDays,
            int idleHideDays,
            int promoteWarn1Days,
            int promoteWarn2Days,
            int promoteDeadlineDays,
            int promoteHideGraceDays,
            String admin) {
        String cleanAdmin = requireSandboxAdmin(admin);
        validateSettings(idleWarnDays, idleHideDays, promoteWarn1Days, promoteWarn2Days,
                promoteDeadlineDays, promoteHideGraceDays);
        SandboxPruningSettings current = store.loadSettings();
        SandboxPruningSettings next = new SandboxPruningSettings(
                dryRun,
                idleWarnDays,
                idleHideDays,
                promoteWarn1Days,
                promoteWarn2Days,
                promoteDeadlineDays,
                promoteHideGraceDays,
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
        return runBatch(DEFAULT_BATCH_SIZE);
    }

    public RunSummary runBatch(int batchSize) {
        if (!environment.sandbox()) {
            return RunSummary.EMPTY;
        }
        int limit = Math.max(1, batchSize);
        Instant now = clock.instant();
        Instant expiresAt = now.plus(CLAIM_LEASE);
        SandboxPruningSettings settings = store.loadSettings();
        Map<String, Instant> createdMap = store.findAllLocationCreatedAt();
        List<TenantLocation> all = locations.getAllLocations().stream()
                .filter(loc -> loc != null && loc.tenantId() != null && !deletionPort.isProtectedTenant(loc.tenantId()))
                .sorted(Comparator.comparing(TenantLocation::tenantId))
                .toList();

        int evaluated = 0;
        int emailsQueued = 0;
        int hidden = 0;
        int skippedPromoted = 0;
        int skippedExempt = 0;
        int skippedUnreachable = 0;

        for (TenantLocation loc : all) {
            if (evaluated >= limit) {
                break;
            }
            String tenantId = loc.tenantId();
            String claimToken = UUID.randomUUID().toString();
            if (!store.tryClaim(tenantId, claimToken, now, expiresAt)) {
                continue;
            }
            evaluated++;
            try {
                SandboxPruningState existing = store.findState(tenantId).orElse(null);
                Instant createdAt = createdMap.getOrDefault(tenantId, now);

                if (loc.isPendingDelete() || loc.isClosed()) {
                    store.saveEvaluation(stateWithOutcome(tenantId, existing,
                            SandboxPruningStage.HIDDEN, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                    continue;
                }

                // Never prune a sandbox location that has a production copy (or when production is unreachable).
                if (isLinkedSandbox()) {
                    if (sandboxLink == null) {
                        skippedUnreachable++;
                        store.saveEvaluation(stateWithOutcome(tenantId, existing,
                                SandboxPruningStage.SKIPPED_UNREACHABLE, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                        continue;
                    }
                    SandboxLinkPort.ProductionLocationStatus prodStatus;
                    try {
                        prodStatus = sandboxLink.fetchProductionLocationStatus(tenantId, loc.ownerUsername());
                    } catch (RuntimeException e) {
                        log.warn("Skipping sandbox pruning for '{}': production unreachable ({})", tenantId, e.getMessage());
                        skippedUnreachable++;
                        store.saveEvaluation(stateWithOutcome(tenantId, existing,
                                SandboxPruningStage.SKIPPED_UNREACHABLE, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                        continue;
                    }
                    if (prodStatus != null && prodStatus.exists()) {
                        skippedPromoted++;
                        store.saveEvaluation(stateWithOutcome(tenantId, existing,
                                SandboxPruningStage.PROMOTED, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                        continue;
                    }
                }

                if (adminExceptions != null && adminExceptions.isPruningExempt(tenantId, loc.ownerUsername())) {
                    skippedExempt++;
                    store.saveEvaluation(stateWithOutcome(tenantId, existing,
                            SandboxPruningStage.EXEMPT, SandboxPruningAction.NONE, null, null, null, now), claimToken);
                    continue;
                }

                EffectiveThresholds thresholds = effectiveThresholds(tenantId, loc.ownerUsername(), settings);
                PlannedEvaluation plan = evaluate(createdAt, existing, thresholds, now);

                if (settings.dryRun()) {
                    SandboxPruningAction wouldAction = plan.dueAction() != SandboxPruningAction.NONE
                            ? plan.dueAction()
                            : plan.nextAction();
                    Instant wouldAt = plan.dueAction() != SandboxPruningAction.NONE
                            ? now
                            : plan.nextActionAt();
                    store.saveEvaluation(stateWithOutcome(tenantId, existing,
                            plan.stage(), plan.nextAction(), plan.nextActionAt(), wouldAction, wouldAt, now), claimToken);
                    continue;
                }

                // Live mode (dryRun == false)
                Instant idleWarnedAt = existing == null ? null : existing.idleWarnedAt();
                Instant promoteWarn1At = existing == null ? null : existing.promoteWarn1At();
                Instant promoteWarn2At = existing == null ? null : existing.promoteWarn2At();
                Instant promoteDeadlineAt = existing == null ? null : existing.promoteDeadlineNotifiedAt();
                SandboxPruningStage finalStage = plan.stage();
                SandboxPruningAction finalNextAction = plan.nextAction();
                Instant finalNextActionAt = plan.nextActionAt();

                switch (plan.dueAction()) {
                    case HIDE_IDLE, HIDE_UNPROMOTED -> {
                        int undoDays = adminExceptions != null
                                ? adminExceptions.effectiveUndoDays(tenantId, LocationLifecycleService.DEFAULT_UNDO_DAYS)
                                : LocationLifecycleService.DEFAULT_UNDO_DAYS;
                        Instant eraseAfter = now.plus(undoDays, ChronoUnit.DAYS);
                        locations.markPendingDelete(tenantId, "sandbox-pruning", now, eraseAfter, null);
                        hidden++;
                        finalStage = SandboxPruningStage.HIDDEN;
                        finalNextAction = SandboxPruningAction.NONE;
                        finalNextActionAt = null;
                        log.info("Sandbox pruning hid location '{}' (reason={}, eraseAfter={})",
                                tenantId, plan.dueAction(), eraseAfter);
                    }
                    case SEND_IDLE_WARNING -> {
                        if (idleWarnedAt == null) {
                            enqueueNotice(tenantId, PURPOSE_IDLE_WARN, now);
                            idleWarnedAt = now;
                            emailsQueued++;
                        }
                    }
                    case SEND_PROMOTE_REMINDER_1 -> {
                        if (promoteWarn1At == null) {
                            enqueueNotice(tenantId, PURPOSE_PROMOTE_WARN1, now);
                            promoteWarn1At = now;
                            emailsQueued++;
                        }
                    }
                    case SEND_PROMOTE_REMINDER_2 -> {
                        if (promoteWarn2At == null) {
                            enqueueNotice(tenantId, PURPOSE_PROMOTE_WARN2, now);
                            promoteWarn2At = now;
                            emailsQueued++;
                        }
                    }
                    case SEND_PROMOTE_DEADLINE -> {
                        if (promoteDeadlineAt == null) {
                            enqueueNotice(tenantId, PURPOSE_PROMOTE_DEADLINE, now);
                            promoteDeadlineAt = now;
                            emailsQueued++;
                        }
                    }
                    case NONE -> {
                        // Nothing due now.
                    }
                }

                SandboxPruningState updated = new SandboxPruningState(
                        tenantId,
                        existing == null ? null : existing.lastLoginAt(),
                        idleWarnedAt,
                        promoteWarn1At,
                        promoteWarn2At,
                        promoteDeadlineAt,
                        finalStage,
                        finalNextAction,
                        finalNextActionAt,
                        null,
                        null,
                        now);
                store.saveEvaluation(updated, claimToken);
            } catch (RuntimeException e) {
                log.warn("Sandbox pruning failed for location '{}': {}", tenantId, e.getMessage());
                store.releaseClaim(tenantId, claimToken);
            }
        }

        return new RunSummary(evaluated, emailsQueued, hidden, skippedPromoted, skippedExempt, skippedUnreachable, settings.dryRun());
    }

    private void enqueueNotice(String tenantId, String purpose, Instant now) {
        if (mailOutbox != null) {
            mailOutbox.enqueueSandboxPruningNotice(tenantId, purpose, now);
        }
    }

    private PlannedEvaluation evaluate(
            Instant createdAt,
            SandboxPruningState existing,
            EffectiveThresholds t,
            Instant now) {
        Instant lastLogin = existing == null ? null : existing.lastLoginAt();
        Instant lastActivity = (lastLogin != null && lastLogin.isAfter(createdAt)) ? lastLogin : createdAt;

        Instant idleWarnAt = lastActivity.plus(t.idleWarnDays(), ChronoUnit.DAYS);
        Instant idleHideAt = lastActivity.plus(t.idleHideDays(), ChronoUnit.DAYS);
        Instant promoteWarn1At = createdAt.plus(t.promoteWarn1Days(), ChronoUnit.DAYS);
        Instant promoteWarn2At = createdAt.plus(t.promoteWarn2Days(), ChronoUnit.DAYS);
        Instant promoteDeadlineAt = createdAt.plus(t.promoteDeadlineDays(), ChronoUnit.DAYS);
        Instant promoteHideAt = createdAt.plus(t.promoteHideDays(), ChronoUnit.DAYS);

        // 1. Hide due (idle or unpromoted deadline + grace)
        if (!now.isBefore(idleHideAt)) {
            return new PlannedEvaluation(
                    SandboxPruningStage.IDLE_HIDE_DUE,
                    SandboxPruningAction.HIDE_IDLE,
                    SandboxPruningAction.HIDE_IDLE,
                    idleHideAt);
        }
        if (!now.isBefore(promoteHideAt)) {
            return new PlannedEvaluation(
                    SandboxPruningStage.PROMOTE_HIDE_DUE,
                    SandboxPruningAction.HIDE_UNPROMOTED,
                    SandboxPruningAction.HIDE_UNPROMOTED,
                    promoteHideAt);
        }

        // 2. Determine current stage & due email notice (most urgent first)
        boolean idleWarnSent = existing != null && existing.idleWarnedAt() != null;
        boolean p1Sent = existing != null && existing.promoteWarn1At() != null;
        boolean p2Sent = existing != null && existing.promoteWarn2At() != null;
        boolean pDeadlineSent = existing != null && existing.promoteDeadlineNotifiedAt() != null;

        SandboxPruningStage stage = SandboxPruningStage.ACTIVE;
        SandboxPruningAction dueAction = SandboxPruningAction.NONE;

        if (!now.isBefore(promoteDeadlineAt)) {
            stage = SandboxPruningStage.PROMOTE_DEADLINE;
            if (!pDeadlineSent) {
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
            if (dueAction == SandboxPruningAction.NONE && !idleWarnSent) {
                dueAction = SandboxPruningAction.SEND_IDLE_WARNING;
            }
        }

        // 3. Determine earliest upcoming milestone (idle vs promote)
        SandboxPruningAction nextIdleAction = now.isBefore(idleWarnAt)
                ? SandboxPruningAction.SEND_IDLE_WARNING
                : SandboxPruningAction.HIDE_IDLE;
        Instant nextIdleTime = now.isBefore(idleWarnAt) ? idleWarnAt : idleHideAt;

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
        } else {
            nextPromoteAction = SandboxPruningAction.HIDE_UNPROMOTED;
            nextPromoteTime = promoteHideAt;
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

    private EffectiveThresholds effectiveThresholds(String tenantId, String ownerUsername, SandboxPruningSettings settings) {
        if (adminExceptions == null) {
            return new EffectiveThresholds(
                    settings.idleWarnDays(),
                    settings.idleHideDays(),
                    settings.promoteWarn1Days(),
                    settings.promoteWarn2Days(),
                    settings.promoteDeadlineDays(),
                    settings.promoteHideDays());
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
        int effPromoteHide = effPromoteDeadline + settings.promoteHideGraceDays();

        return new EffectiveThresholds(
                effIdleWarn,
                effIdleHide,
                effPromoteWarn1,
                effPromoteWarn2,
                effPromoteDeadline,
                effPromoteHide);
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

    private static SandboxPruningState stateWithOutcome(
            String tenantId,
            SandboxPruningState existing,
            SandboxPruningStage stage,
            SandboxPruningAction nextAction,
            Instant nextActionAt,
            SandboxPruningAction dryRunWouldAction,
            Instant dryRunWouldAt,
            Instant now) {
        return new SandboxPruningState(
                tenantId,
                existing == null ? null : existing.lastLoginAt(),
                existing == null ? null : existing.idleWarnedAt(),
                existing == null ? null : existing.promoteWarn1At(),
                existing == null ? null : existing.promoteWarn2At(),
                existing == null ? null : existing.promoteDeadlineNotifiedAt(),
                stage,
                nextAction,
                nextActionAt,
                dryRunWouldAction,
                dryRunWouldAt,
                now);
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
            int promoteHideGraceDays) {
        requirePositiveRange("idleWarnDays", idleWarnDays);
        requirePositiveRange("idleHideDays", idleHideDays);
        requirePositiveRange("promoteWarn1Days", promoteWarn1Days);
        requirePositiveRange("promoteWarn2Days", promoteWarn2Days);
        requirePositiveRange("promoteDeadlineDays", promoteDeadlineDays);
        requirePositiveRange("promoteHideGraceDays", promoteHideGraceDays);
        if (idleWarnDays >= idleHideDays) {
            throw new IllegalArgumentException("Idle warning days must be strictly less than idle hide days.");
        }
        if (promoteWarn1Days >= promoteWarn2Days) {
            throw new IllegalArgumentException("First promotion reminder must be strictly less than second reminder.");
        }
        if (promoteWarn2Days >= promoteDeadlineDays) {
            throw new IllegalArgumentException("Second promotion reminder must be strictly less than promotion deadline.");
        }
    }

    private static void requirePositiveRange(String name, int value) {
        if (value < 1 || value > MAX_DAYS) {
            throw new IllegalArgumentException(name + " must be between 1 and " + MAX_DAYS + ".");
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
        return String.join("; ", changes);
    }
}
