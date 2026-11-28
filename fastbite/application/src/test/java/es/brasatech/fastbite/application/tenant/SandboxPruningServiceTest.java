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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SandboxPruningServiceTest {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");

    private InMemoryStore store;
    private TenantLocationService locations;
    private TenantDeletionPort deletionPort;
    private AdminExceptionService adminExceptions;
    private AccountMailOutboxPort mailOutbox;
    private SandboxLinkPort sandboxLink;
    private PlatformAdmins admins;

    @BeforeEach
    void setUp() {
        store = new InMemoryStore();
        locations = mock(TenantLocationService.class);
        deletionPort = mock(TenantDeletionPort.class);
        adminExceptions = mock(AdminExceptionService.class);
        mailOutbox = mock(AccountMailOutboxPort.class);
        sandboxLink = mock(SandboxLinkPort.class);
        admins = new PlatformAdmins("brasatech");

        when(deletionPort.isProtectedTenant(anyString())).thenAnswer(inv -> {
            String t = inv.getArgument(0);
            return "default".equals(t) || "kebab".equals(t) || "public".equals(t);
        });
        when(adminExceptions.isPruningExempt(anyString(), anyString())).thenReturn(false);
        when(adminExceptions.isUnderLegalHold(anyString(), anyString())).thenReturn(false);
        when(adminExceptions.effectivePruningDays(anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> OptionalInt.of(inv.getArgument(2)));
        when(adminExceptions.effectiveUndoDays(anyString(), anyInt()))
                .thenAnswer(inv -> inv.getArgument(1));
        when(mailOutbox.enqueueSandboxPruningNotice(anyString(), anyString(), any(), any())).thenReturn(true);
    }

    private SandboxPruningService serviceAt(Instant now, boolean sandbox, PlatformLink link) {
        return serviceAt(now, sandbox, link, true);
    }

    private SandboxPruningService serviceAt(Instant now, boolean sandbox, PlatformLink link, boolean liveAllowed) {
        return new SandboxPruningService(
                store,
                locations,
                deletionPort,
                adminExceptions,
                mailOutbox,
                new PlatformEnvironment(sandbox ? "sandbox" : "production"),
                link,
                sandboxLink,
                admins,
                Clock.fixed(now, ZoneOffset.UTC),
                liveAllowed);
    }

    private static TenantLocation loc(String tenantId, String owner) {
        return new TenantLocation("id-" + tenantId, owner, tenantId, "RESTAURANT", null);
    }

    @Test
    void idleBoundaries25_26_32_33DaysAndHideEmailInLiveMode() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);

        // Day 25: active, no email, no hide
        SandboxPruningService.RunSummary d25 = serviceAt(T0.plus(25, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d25.emailsQueued()).isZero();
        assertThat(d25.hidden()).isZero();
        assertThat(store.states.get("bistro").lastStage()).isEqualTo(SandboxPruningStage.ACTIVE);
        assertThat(store.states.get("bistro").nextAction()).isEqualTo(SandboxPruningAction.SEND_IDLE_WARNING);

        // Day 26: idle warning email queued once with real days/date payload
        SandboxPruningService.RunSummary d26 = serviceAt(T0.plus(26, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d26.emailsQueued()).isEqualTo(1);
        assertThat(d26.hidden()).isZero();
        assertThat(store.states.get("bistro").lastStage()).isEqualTo(SandboxPruningStage.IDLE_WARNING);
        ArgumentCaptor<String> warnPayload = ArgumentCaptor.forClass(String.class);
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(
                eq("bistro"), eq(SandboxPruningService.PURPOSE_IDLE_WARN), warnPayload.capture(), any());
        assertThat(warnPayload.getValue()).contains("days=26").contains("grace=7").contains("date=");

        // Day 32: still warned, email NOT sent again, not hidden yet
        SandboxPruningService.RunSummary d32 = serviceAt(T0.plus(32, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d32.emailsQueued()).isZero();
        assertThat(d32.hidden()).isZero();
        verify(locations, never()).markPendingDelete(anyString(), anyString(), any(), any(), any());

        // Day 33: hidden with 7-day undo window AND hide service email queued
        Instant day33 = T0.plus(33, ChronoUnit.DAYS);
        SandboxPruningService.RunSummary d33 = serviceAt(day33, true, null).runBatch();
        assertThat(d33.hidden()).isEqualTo(1);
        assertThat(d33.emailsQueued()).isEqualTo(1);
        assertThat(store.states.get("bistro").lastStage()).isEqualTo(SandboxPruningStage.HIDDEN);
        verify(locations).markPendingDelete("bistro", "sandbox-pruning", day33, day33.plus(7, ChronoUnit.DAYS), null);
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(
                eq("bistro"), eq(SandboxPruningService.PURPOSE_HIDDEN), anyString(), eq(day33));
    }

    @Test
    void neverHidesWithoutPriorWarningWhenSwitchingDryRunOff() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("oldidle", "ana"), loc("oldage", "luis")));
        store.register("oldidle", T0);
        store.register("oldage", T0);
        store.recordLogin("oldage", T0.plus(79, ChronoUnit.DAYS));

        // Day 80: neither has ever received a warning! Must warn first, NEVER hide immediately.
        Instant day80 = T0.plus(80, ChronoUnit.DAYS);
        SandboxPruningService.RunSummary d80 = serviceAt(day80, true, null).runBatch();
        assertThat(d80.hidden()).isZero();
        assertThat(d80.emailsQueued()).isEqualTo(2);
        verify(locations, never()).markPendingDelete(anyString(), anyString(), any(), any(), any());

        // Day 86 (6 days after warning): still in grace window, not hidden yet
        SandboxPruningService.RunSummary d86 = serviceAt(day80.plus(6, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d86.hidden()).isZero();

        // Day 87 (7 days after warning): now eligible to hide
        SandboxPruningService.RunSummary d87 = serviceAt(day80.plus(7, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d87.hidden()).isEqualTo(2);
    }

    @Test
    void doesNotMarkStageSentWhenEnqueueReturnsFalse() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("nomail", "ana")));
        store.register("nomail", T0);
        when(mailOutbox.enqueueSandboxPruningNotice(anyString(), anyString(), any(), any())).thenReturn(false);

        SandboxPruningService.RunSummary d26 = serviceAt(T0.plus(26, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d26.emailsQueued()).isZero();
        assertThat(store.states.get("nomail").idleWarnedAt()).isNull();
    }

    @Test
    void undoGrantsFreshGraceWindowBeforeHidingAgain() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("restored", "ana")));
        store.register("restored", T0);
        store.recordLogin("restored", T0.plus(69, ChronoUnit.DAYS));

        // Warn at day 60, then simulate hide + owner undo at day 70
        serviceAt(T0.plus(60, ChronoUnit.DAYS), true, null).runBatch();
        Instant day70 = T0.plus(70, ChronoUnit.DAYS);
        serviceAt(day70, true, null).recordUndo("restored");

        // Day 71 and Day 76: inside 7-day undo grace -> MUST NOT hide!
        SandboxPruningService.RunSummary d71 = serviceAt(day70.plus(1, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d71.hidden()).isZero();
        SandboxPruningService.RunSummary d76 = serviceAt(day70.plus(6, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d76.hidden()).isZero();
        verify(locations, never()).markPendingDelete(anyString(), anyString(), any(), any(), any());

        // Day 77 (7 days after undo): grace elapsed -> sends a FRESH deadline notice first (does not hide immediately!)
        Instant day77 = day70.plus(7, ChronoUnit.DAYS);
        SandboxPruningService.RunSummary d77 = serviceAt(day77, true, null).runBatch();
        assertThat(d77.hidden()).isZero();
        assertThat(d77.emailsQueued()).isEqualTo(1);
        verify(locations, never()).markPendingDelete(anyString(), anyString(), any(), any(), any());

        // Day 84 (7 days after fresh notice): now eligible to hide
        SandboxPruningService.RunSummary d84 = serviceAt(day77.plus(7, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d84.hidden()).isEqualTo(1);
    }

    @Test
    void ageWithoutPromotionBoundaries44_45_55_59_60_67DaysInLiveMode() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("cafe", "luis")));
        store.register("cafe", T0);

        store.recordLogin("cafe", T0.plus(43, ChronoUnit.DAYS));
        assertThat(serviceAt(T0.plus(44, ChronoUnit.DAYS), true, null).runBatch().emailsQueued()).isZero();

        assertThat(serviceAt(T0.plus(45, ChronoUnit.DAYS), true, null).runBatch().emailsQueued()).isEqualTo(1);
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(eq("cafe"), eq(SandboxPruningService.PURPOSE_PROMOTE_WARN1), anyString(), any());

        store.recordLogin("cafe", T0.plus(54, ChronoUnit.DAYS));
        assertThat(serviceAt(T0.plus(55, ChronoUnit.DAYS), true, null).runBatch().emailsQueued()).isEqualTo(1);
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(eq("cafe"), eq(SandboxPruningService.PURPOSE_PROMOTE_WARN2), anyString(), any());

        store.recordLogin("cafe", T0.plus(58, ChronoUnit.DAYS));
        assertThat(serviceAt(T0.plus(59, ChronoUnit.DAYS), true, null).runBatch().emailsQueued()).isZero();

        assertThat(serviceAt(T0.plus(60, ChronoUnit.DAYS), true, null).runBatch().emailsQueued()).isEqualTo(1);
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(eq("cafe"), eq(SandboxPruningService.PURPOSE_PROMOTE_DEADLINE), anyString(), any());

        store.recordLogin("cafe", T0.plus(65, ChronoUnit.DAYS));
        assertThat(serviceAt(T0.plus(66, ChronoUnit.DAYS), true, null).runBatch().hidden()).isZero();

        Instant day67 = T0.plus(67, ChronoUnit.DAYS);
        assertThat(serviceAt(day67, true, null).runBatch().hidden()).isEqualTo(1);
        verify(locations).markPendingDelete("cafe", "sandbox-pruning", day67, day67.plus(7, ChronoUnit.DAYS), null);
    }

    @Test
    void dryRunDefaultDoesNothingAndRecordsWouldAction() {
        assertThat(store.loadSettings().dryRun()).isTrue();
        when(locations.getAllLocations()).thenReturn(List.of(loc("tapas", "maria")));
        store.register("tapas", T0);

        Instant day33 = T0.plus(33, ChronoUnit.DAYS);
        SandboxPruningService.RunSummary summary = serviceAt(day33, true, null).runBatch();
        assertThat(summary.dryRun()).isTrue();
        assertThat(summary.evaluated()).isEqualTo(1);
        assertThat(summary.emailsQueued()).isZero();
        assertThat(summary.hidden()).isZero();
        verify(mailOutbox, never()).enqueueSandboxPruningNotice(anyString(), anyString(), any(), any());
        verify(locations, never()).markPendingDelete(anyString(), anyString(), any(), any(), any());
        assertThat(store.states.get("tapas").dryRunWouldAction()).isEqualTo(SandboxPruningAction.SEND_IDLE_WARNING);
    }

    @Test
    void exceptionsOverrideDefaultsBothFullExemptAndCustomDays() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("exemptloc", "ana"), loc("extendedloc", "luis")));
        store.register("exemptloc", T0);
        store.register("extendedloc", T0);

        when(adminExceptions.isPruningExempt("exemptloc", "ana")).thenReturn(true);
        when(adminExceptions.effectivePruningDays(eq("extendedloc"), eq("luis"), anyInt()))
                .thenReturn(OptionalInt.of(90));

        SandboxPruningService.RunSummary d70 = serviceAt(T0.plus(70, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d70.skippedExempt()).isEqualTo(1);
        assertThat(d70.hidden()).isZero();
        assertThat(store.states.get("exemptloc").lastStage()).isEqualTo(SandboxPruningStage.EXEMPT);
        assertThat(store.states.get("extendedloc").lastStage()).isEqualTo(SandboxPruningStage.ACTIVE);
    }

    @Test
    void promotedLocationsAndTwoConsecutiveUnreachableStopBatch() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(
                loc("a_liveprod", "ana"), loc("b_down1", "luis"), loc("c_down2", "marta"), loc("d_never_called", "pepe")));
        store.register("a_liveprod", T0);
        store.recordLogin("a_liveprod", T0.plus(75, ChronoUnit.DAYS));
        store.register("b_down1", T0);
        store.register("c_down2", T0);
        store.register("d_never_called", T0);

        PlatformLink link = new PlatformLink(new PlatformEnvironment("sandbox"), "https://fastbite.example", "", "0123456789abcdef0123456789abcdef", false);
        when(sandboxLink.fetchProductionLocationStatusForPruning("a_liveprod", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));
        when(sandboxLink.fetchProductionLocationStatusForPruning("b_down1", "luis"))
                .thenThrow(new SandboxLinkPort.Unavailable("404"));
        when(sandboxLink.fetchProductionLocationStatusForPruning("c_down2", "marta"))
                .thenThrow(new SandboxLinkPort.Unavailable("timeout"));

        SandboxPruningService.RunSummary summary = serviceAt(T0.plus(80, ChronoUnit.DAYS), true, link).runBatch();
        assertThat(summary.skippedPromoted()).isEqualTo(1);
        assertThat(summary.skippedUnreachable()).isEqualTo(2);
        assertThat(summary.evaluated()).isEqualTo(3); // Stopped right after 2 consecutive unreachable!
        verify(sandboxLink, never()).fetchProductionLocationStatusForPruning("d_never_called", "pepe");
        assertThat(store.claimTokens).isEmpty(); // Remaining claim released!
    }

    @Test
    void fleetOf320LocationsAllEvaluatedAcrossRunsWithoutStarvation() {
        List<TenantLocation> fleet = new ArrayList<>();
        for (int i = 0; i < 320; i++) {
            String slug = String.format("shop%03d", i);
            fleet.add(loc(slug, "owner" + i));
            store.register(slug, T0);
        }
        when(locations.getAllLocations()).thenReturn(fleet);

        Instant now = T0.plus(10, ChronoUnit.DAYS);
        int totalEvaluated = 0;
        for (int run = 0; run < 16; run++) {
            SandboxPruningService.RunSummary summary = serviceAt(now.plusSeconds(run * 5L), true, null).runBatch(20, null);
            totalEvaluated += summary.evaluated();
        }
        assertThat(totalEvaluated).isEqualTo(320);
        // 17th run within 6h cooldown does nothing
        assertThat(serviceAt(now.plusSeconds(100), true, null).runBatch(20, null).evaluated()).isZero();
        for (int i = 0; i < 320; i++) {
            assertThat(store.states.get(String.format("shop%03d", i)).lastEvaluatedAt()).isNotNull();
        }
    }

    @Test
    void activityThrottleWritesAtMostOncePer24Hours() {
        SandboxPruningService svc = serviceAt(T0, true, null);
        svc.recordActivityThrottled("pos1");
        svc.recordActivityThrottled("pos1");
        assertThat(store.loginWriteCount).isEqualTo(1);
    }

    @Test
    void settingsLiveModeLockedForcesDryRunInBothRunBatchAndSave() {
        // DB has dry_run=false, but server property liveAllowed=false -> runBatch MUST NOT hide or email!
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("protected", "ana")));
        store.register("protected", T0);

        SandboxPruningService locked = serviceAt(T0.plus(40, ChronoUnit.DAYS), true, null, false);
        SandboxPruningService.RunSummary run = locked.runBatch();
        assertThat(run.dryRun()).isTrue();
        assertThat(run.hidden()).isZero();
        assertThat(run.emailsQueued()).isZero();
        verify(mailOutbox, never()).enqueueSandboxPruningNotice(anyString(), anyString(), any(), any());
        verify(locations, never()).markPendingDelete(anyString(), anyString(), any(), any(), any());

        // Saving when liveAllowed=false forces dry_run=true instead of throwing, so admin can always save thresholds
        SandboxPruningSettings forced = locked.updateSettings(false, true, 24, 33, 45, 55, 60, 7, 7, "brasatech");
        assertThat(forced.dryRun()).isTrue();
        assertThat(forced.idleWarnDays()).isEqualTo(24);

        // liveAllowed=true still requires confirmLive=true when switching from dry_run=true to false
        SandboxPruningService unlocked = serviceAt(T0, true, null, true);
        assertThatThrownBy(() -> unlocked.updateSettings(false, false, 24, 33, 45, 55, 60, 7, 7, "brasatech"))
                .isInstanceOf(LocalizedRejection.class)
                .satisfies(e -> assertThat(((LocalizedRejection) e).key()).isEqualTo("workspace.pruning.error.live_confirm_required"));

        // Missing dryRun (null) keeps dry_run=true unchanged
        SandboxPruningSettings kept = unlocked.updateSettings(null, false, 23, 33, 45, 55, 60, 7, 7, "brasatech");
        assertThat(kept.dryRun()).isTrue();

        SandboxPruningSettings live = unlocked.updateSettings(false, true, 24, 33, 45, 55, 60, 7, 7, "brasatech");
        assertThat(live.dryRun()).isFalse();
    }

    @Test
    void productionEnvironmentNeverRunsPruning() {
        when(locations.getAllLocations()).thenReturn(List.of(loc("prodloc", "ana")));
        store.register("prodloc", T0);
        assertThat(serviceAt(T0.plus(90, ChronoUnit.DAYS), false, null).runBatch())
                .isEqualTo(SandboxPruningService.RunSummary.EMPTY);
    }

    private static final class InMemoryStore implements SandboxPruningStore {
        SandboxPruningSettings settings = SandboxPruningSettings.DEFAULTS;
        final List<SandboxPruningSettingsAudit> audits = new ArrayList<>();
        final Map<String, SandboxPruningState> states = new HashMap<>();
        final Map<String, Instant> createdAt = new HashMap<>();
        final Map<String, String> claimTokens = new HashMap<>();
        final Map<String, Instant> claimExpires = new HashMap<>();
        int loginWriteCount = 0;

        void register(String tenantId, Instant created) {
            createdAt.put(tenantId, created);
            states.putIfAbsent(tenantId, new SandboxPruningState(tenantId, null, null, null, null, null, null, null, null, null, null, null, null, null));
        }

        @Override
        public SandboxPruningSettings loadSettings() {
            return settings;
        }

        @Override
        public SandboxPruningSettings saveSettings(SandboxPruningSettings s, String changedBy, Instant changedAt, String changesSummary) {
            this.settings = new SandboxPruningSettings(s.dryRun(), s.idleWarnDays(), s.idleHideDays(),
                    s.promoteWarn1Days(), s.promoteWarn2Days(), s.promoteDeadlineDays(), s.promoteHideGraceDays(),
                    s.undoGraceDays(), changedBy, changedAt);
            audits.add(0, new SandboxPruningSettingsAudit(UUID.randomUUID(), changedBy, changedAt, changesSummary));
            return this.settings;
        }

        @Override
        public List<SandboxPruningSettingsAudit> listAudit(int limit) {
            return audits.stream().limit(limit).toList();
        }

        @Override
        public Optional<SandboxPruningState> findState(String tenantId) {
            return Optional.ofNullable(states.get(tenantId));
        }

        @Override
        public Map<String, SandboxPruningState> findAllStates() {
            return Map.copyOf(states);
        }

        @Override
        public Map<String, Instant> findAllLocationCreatedAt() {
            return Map.copyOf(createdAt);
        }

        @Override
        public void recordLogin(String tenantId, Instant loginAt) {
            loginWriteCount++;
            SandboxPruningState prev = states.get(tenantId);
            if (prev == null) {
                states.put(tenantId, new SandboxPruningState(tenantId, loginAt, null, null, null, null, null, null, null, null, null, null, null, null));
            } else if (prev.lastLoginAt() == null || prev.lastLoginAt().isBefore(loginAt)) {
                states.put(tenantId, new SandboxPruningState(tenantId, loginAt, null,
                        prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                        prev.lastHiddenAt(), prev.lastUndoneAt(),
                        prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                        prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt()));
            }
        }

        @Override
        public void recordUndo(String tenantId, Instant undoneAt) {
            SandboxPruningState prev = states.get(tenantId);
            if (prev == null) {
                states.put(tenantId, new SandboxPruningState(tenantId, null, null, null, null, null, null, undoneAt, null, null, null, null, null, null));
            } else {
                states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                        prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                        prev.lastHiddenAt(), undoneAt,
                        prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                        prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt()));
            }
        }

        @Override
        public void deleteState(String tenantId) {
            states.remove(tenantId);
            claimTokens.remove(tenantId);
            claimExpires.remove(tenantId);
        }

        @Override
        public List<String> claimBatch(String claimToken, Instant now, Instant expiresAt, Instant evaluateBefore, int limit) {
            List<String> eligible = states.values().stream()
                    .filter(s -> {
                        Instant exp = claimExpires.get(s.tenantId());
                        return exp == null || !exp.isAfter(now);
                    })
                    .filter(s -> s.lastEvaluatedAt() == null || s.lastEvaluatedAt().isBefore(evaluateBefore))
                    .sorted(Comparator.comparing(SandboxPruningState::lastEvaluatedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                            .thenComparing(SandboxPruningState::tenantId))
                    .limit(limit)
                    .map(SandboxPruningState::tenantId)
                    .toList();
            for (String t : eligible) {
                claimTokens.put(t, claimToken);
                claimExpires.put(t, expiresAt);
            }
            return eligible;
        }

        @Override
        public void saveEvaluation(EvaluationUpdate u, String claimToken) {
            if (!claimToken.equals(claimTokens.get(u.tenantId()))) {
                return;
            }
            SandboxPruningState prev = states.get(u.tenantId());
            Instant idleWarned = u.newIdleWarnedAt() != null
                    && (prev.lastLoginAt() == null || !prev.lastLoginAt().isAfter(u.newIdleWarnedAt()))
                    ? u.newIdleWarnedAt()
                    : prev.idleWarnedAt();
            states.put(u.tenantId(), new SandboxPruningState(
                    u.tenantId(),
                    prev.lastLoginAt(),
                    idleWarned,
                    u.newPromoteWarn1At() != null ? u.newPromoteWarn1At() : prev.promoteWarn1At(),
                    u.newPromoteWarn2At() != null ? u.newPromoteWarn2At() : prev.promoteWarn2At(),
                    u.newPromoteDeadlineNotifiedAt() != null ? u.newPromoteDeadlineNotifiedAt() : prev.promoteDeadlineNotifiedAt(),
                    u.newHiddenAt() != null ? u.newHiddenAt() : prev.lastHiddenAt(),
                    prev.lastUndoneAt(),
                    u.lastStage(),
                    u.nextAction(),
                    u.nextActionAt(),
                    u.dryRunWouldAction(),
                    u.dryRunWouldAt(),
                    u.lastEvaluatedAt()));
            claimTokens.remove(u.tenantId());
            claimExpires.remove(u.tenantId());
        }

        @Override
        public void releaseClaim(String tenantId, String claimToken) {
            if (claimToken.equals(claimTokens.get(tenantId))) {
                claimTokens.remove(tenantId);
                claimExpires.remove(tenantId);
            }
        }
    }
}
