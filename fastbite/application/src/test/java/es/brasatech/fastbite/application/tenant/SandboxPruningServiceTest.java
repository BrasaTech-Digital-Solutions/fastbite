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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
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
        when(mailOutbox.enqueueSandboxPruningNotice(anyString(), anyString(), any())).thenReturn(true);
    }

    private SandboxPruningService serviceAt(Instant now, boolean sandbox, PlatformLink link) {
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
                Clock.fixed(now, ZoneOffset.UTC));
    }

    private static TenantLocation loc(String tenantId, String owner) {
        return new TenantLocation("id-" + tenantId, owner, tenantId, "RESTAURANT", null);
    }

    @Test
    void idleBoundaries25_26_32_33DaysInLiveMode() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.createdAt.put("bistro", T0);

        // Day 25: active, no email, no hide
        SandboxPruningService.RunSummary d25 = serviceAt(T0.plus(25, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d25.emailsQueued()).isZero();
        assertThat(d25.hidden()).isZero();
        assertThat(store.states.get("bistro").lastStage()).isEqualTo(SandboxPruningStage.ACTIVE);
        assertThat(store.states.get("bistro").nextAction()).isEqualTo(SandboxPruningAction.SEND_IDLE_WARNING);

        // Day 26: idle warning email queued once
        SandboxPruningService.RunSummary d26 = serviceAt(T0.plus(26, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d26.emailsQueued()).isEqualTo(1);
        assertThat(d26.hidden()).isZero();
        assertThat(store.states.get("bistro").lastStage()).isEqualTo(SandboxPruningStage.IDLE_WARNING);
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(eq("bistro"), eq(SandboxPruningService.PURPOSE_IDLE_WARN), any());

        // Day 32: still warned, email NOT sent again, not hidden yet
        SandboxPruningService.RunSummary d32 = serviceAt(T0.plus(32, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d32.emailsQueued()).isZero();
        assertThat(d32.hidden()).isZero();
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(eq("bistro"), eq(SandboxPruningService.PURPOSE_IDLE_WARN), any());
        verify(locations, never()).markPendingDelete(anyString(), anyString(), any(), any(), any());

        // Day 33: hidden with 7-day undo window
        Instant day33 = T0.plus(33, ChronoUnit.DAYS);
        SandboxPruningService.RunSummary d33 = serviceAt(day33, true, null).runBatch();
        assertThat(d33.hidden()).isEqualTo(1);
        assertThat(store.states.get("bistro").lastStage()).isEqualTo(SandboxPruningStage.HIDDEN);
        verify(locations).markPendingDelete("bistro", "sandbox-pruning", day33, day33.plus(7, ChronoUnit.DAYS), null);
    }

    @Test
    void ageWithoutPromotionBoundaries44_45_55_59_60_67DaysInLiveMode() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("cafe", "luis")));
        store.createdAt.put("cafe", T0);

        // Keep owner logging in regularly so idle threshold never triggers
        store.recordLogin("cafe", T0.plus(43, ChronoUnit.DAYS));

        // Day 44: active, no email
        SandboxPruningService.RunSummary d44 = serviceAt(T0.plus(44, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d44.emailsQueued()).isZero();
        assertThat(store.states.get("cafe").lastStage()).isEqualTo(SandboxPruningStage.ACTIVE);
        assertThat(store.states.get("cafe").nextAction()).isEqualTo(SandboxPruningAction.SEND_PROMOTE_REMINDER_1);

        // Day 45: reminder 1 sent once
        SandboxPruningService.RunSummary d45 = serviceAt(T0.plus(45, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d45.emailsQueued()).isEqualTo(1);
        assertThat(store.states.get("cafe").lastStage()).isEqualTo(SandboxPruningStage.PROMOTE_REMINDER_1);
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(eq("cafe"), eq(SandboxPruningService.PURPOSE_PROMOTE_WARN1), any());

        // Day 55: reminder 2 sent once
        store.recordLogin("cafe", T0.plus(54, ChronoUnit.DAYS));
        SandboxPruningService.RunSummary d55 = serviceAt(T0.plus(55, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d55.emailsQueued()).isEqualTo(1);
        assertThat(store.states.get("cafe").lastStage()).isEqualTo(SandboxPruningStage.PROMOTE_REMINDER_2);
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(eq("cafe"), eq(SandboxPruningService.PURPOSE_PROMOTE_WARN2), any());

        // Day 59: already reminded, no new email
        store.recordLogin("cafe", T0.plus(58, ChronoUnit.DAYS));
        SandboxPruningService.RunSummary d59 = serviceAt(T0.plus(59, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d59.emailsQueued()).isZero();
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(eq("cafe"), eq(SandboxPruningService.PURPOSE_PROMOTE_WARN2), any());

        // Day 60: promotion deadline choice notice sent once
        SandboxPruningService.RunSummary d60 = serviceAt(T0.plus(60, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d60.emailsQueued()).isEqualTo(1);
        assertThat(store.states.get("cafe").lastStage()).isEqualTo(SandboxPruningStage.PROMOTE_DEADLINE);
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(eq("cafe"), eq(SandboxPruningService.PURPOSE_PROMOTE_DEADLINE), any());

        // Day 66: still in 7-day grace period, not hidden yet
        store.recordLogin("cafe", T0.plus(65, ChronoUnit.DAYS));
        SandboxPruningService.RunSummary d66 = serviceAt(T0.plus(66, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d66.hidden()).isZero();
        assertThat(d66.emailsQueued()).isZero();

        // Day 67: hidden with 7-day undo window
        Instant day67 = T0.plus(67, ChronoUnit.DAYS);
        SandboxPruningService.RunSummary d67 = serviceAt(day67, true, null).runBatch();
        assertThat(d67.hidden()).isEqualTo(1);
        assertThat(store.states.get("cafe").lastStage()).isEqualTo(SandboxPruningStage.HIDDEN);
        verify(locations).markPendingDelete("cafe", "sandbox-pruning", day67, day67.plus(7, ChronoUnit.DAYS), null);
    }

    @Test
    void dryRunDefaultDoesNothingAndRecordsWouldAction() {
        assertThat(store.loadSettings().dryRun()).isTrue();
        when(locations.getAllLocations()).thenReturn(List.of(loc("tapas", "maria")));
        store.createdAt.put("tapas", T0);

        Instant day33 = T0.plus(33, ChronoUnit.DAYS);
        SandboxPruningService.RunSummary summary = serviceAt(day33, true, null).runBatch();
        assertThat(summary.dryRun()).isTrue();
        assertThat(summary.evaluated()).isEqualTo(1);
        assertThat(summary.emailsQueued()).isZero();
        assertThat(summary.hidden()).isZero();

        verify(mailOutbox, never()).enqueueSandboxPruningNotice(anyString(), anyString(), any());
        verify(locations, never()).markPendingDelete(anyString(), anyString(), any(), any(), any());

        SandboxPruningState state = store.states.get("tapas");
        assertThat(state.lastStage()).isEqualTo(SandboxPruningStage.IDLE_HIDE_DUE);
        assertThat(state.dryRunWouldAction()).isEqualTo(SandboxPruningAction.HIDE_IDLE);
        assertThat(state.dryRunWouldAt()).isEqualTo(day33);
    }

    @Test
    void exceptionsOverrideDefaultsBothFullExemptAndCustomDays() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("exemptloc", "ana"), loc("extendedloc", "luis")));
        store.createdAt.put("exemptloc", T0);
        store.createdAt.put("extendedloc", T0);

        when(adminExceptions.isPruningExempt("exemptloc", "ana")).thenReturn(true);
        when(adminExceptions.effectivePruningDays(eq("extendedloc"), eq("luis"), anyInt()))
                .thenReturn(OptionalInt.of(90));

        // At day 70, both would normally be hidden, but exemptloc is EXEMPT and extendedloc has 90d override
        SandboxPruningService.RunSummary d70 = serviceAt(T0.plus(70, ChronoUnit.DAYS), true, null).runBatch();
        assertThat(d70.skippedExempt()).isEqualTo(1);
        assertThat(d70.hidden()).isZero();
        assertThat(store.states.get("exemptloc").lastStage()).isEqualTo(SandboxPruningStage.EXEMPT);
        assertThat(store.states.get("extendedloc").lastStage()).isEqualTo(SandboxPruningStage.ACTIVE);
        verify(locations, never()).markPendingDelete(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void claimPreventsSecondInstanceFromDoubleProcessing() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("pizza", "ana")));
        store.createdAt.put("pizza", T0);

        Instant day26 = T0.plus(26, ChronoUnit.DAYS);
        SandboxPruningService.RunSummary first = serviceAt(day26, true, null).runBatch();
        SandboxPruningService.RunSummary second = serviceAt(day26.plusSeconds(30), true, null).runBatch();

        assertThat(first.evaluated()).isEqualTo(1);
        assertThat(first.emailsQueued()).isEqualTo(1);
        assertThat(second.evaluated()).isZero();
        assertThat(second.emailsQueued()).isZero();
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(eq("pizza"), eq(SandboxPruningService.PURPOSE_IDLE_WARN), any());
    }

    @Test
    void promotedLocationsAndUnreachableProductionAreNeverTouched() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("liveprod", "ana"), loc("downprod", "luis")));
        store.createdAt.put("liveprod", T0);
        store.createdAt.put("downprod", T0);

        PlatformLink link = new PlatformLink(new PlatformEnvironment("sandbox"), "https://fastbite.example", "", "0123456789abcdef0123456789abcdef", false);
        when(sandboxLink.fetchProductionLocationStatus("liveprod", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));
        when(sandboxLink.fetchProductionLocationStatus("downprod", "luis"))
                .thenThrow(new SandboxLinkPort.Unavailable("timeout"));

        SandboxPruningService.RunSummary summary = serviceAt(T0.plus(80, ChronoUnit.DAYS), true, link).runBatch();
        assertThat(summary.skippedPromoted()).isEqualTo(1);
        assertThat(summary.skippedUnreachable()).isEqualTo(1);
        assertThat(summary.hidden()).isZero();
        assertThat(summary.emailsQueued()).isZero();
        assertThat(store.states.get("liveprod").lastStage()).isEqualTo(SandboxPruningStage.PROMOTED);
        assertThat(store.states.get("downprod").lastStage()).isEqualTo(SandboxPruningStage.SKIPPED_UNREACHABLE);
        verify(locations, never()).markPendingDelete(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void productionEnvironmentNeverRunsPruning() {
        when(locations.getAllLocations()).thenReturn(List.of(loc("prodloc", "ana")));
        store.createdAt.put("prodloc", T0);
        SandboxPruningService.RunSummary summary = serviceAt(T0.plus(90, ChronoUnit.DAYS), false, null).runBatch();
        assertThat(summary).isEqualTo(SandboxPruningService.RunSummary.EMPTY);
        verify(locations, never()).markPendingDelete(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void settingsValidationAndAuditTrail() {
        SandboxPruningService svc = serviceAt(T0, true, null);
        assertThatThrownBy(() -> svc.updateSettings(true, 0, 33, 45, 55, 60, 7, "brasatech"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> svc.updateSettings(true, 33, 33, 45, 55, 60, 7, "brasatech"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> svc.updateSettings(true, 26, 33, 55, 55, 60, 7, "brasatech"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> svc.updateSettings(true, 26, 33, 45, 60, 60, 7, "brasatech"))
                .isInstanceOf(IllegalArgumentException.class);

        SandboxPruningSettings updated = svc.updateSettings(false, 20, 30, 45, 55, 60, 7, "brasatech");
        assertThat(updated.dryRun()).isFalse();
        assertThat(updated.idleWarnDays()).isEqualTo(20);
        assertThat(store.audits).hasSize(1);
        assertThat(store.audits.getFirst().changedBy()).isEqualTo("brasatech");
        assertThat(store.audits.getFirst().changesSummary())
                .contains("dryRun: true -> false")
                .contains("idleWarnDays: 26 -> 20")
                .contains("idleHideDays: 33 -> 30");
    }

    private static final class InMemoryStore implements SandboxPruningStore {
        SandboxPruningSettings settings = SandboxPruningSettings.DEFAULTS;
        final List<SandboxPruningSettingsAudit> audits = new ArrayList<>();
        final Map<String, SandboxPruningState> states = new HashMap<>();
        final Map<String, Instant> createdAt = new HashMap<>();
        final Map<String, String> claimTokens = new HashMap<>();
        final Map<String, Instant> claimExpires = new HashMap<>();

        @Override
        public SandboxPruningSettings loadSettings() {
            return settings;
        }

        @Override
        public SandboxPruningSettings saveSettings(SandboxPruningSettings s, String changedBy, Instant changedAt, String changesSummary) {
            this.settings = new SandboxPruningSettings(s.dryRun(), s.idleWarnDays(), s.idleHideDays(),
                    s.promoteWarn1Days(), s.promoteWarn2Days(), s.promoteDeadlineDays(), s.promoteHideGraceDays(),
                    changedBy, changedAt);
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
            SandboxPruningState prev = states.get(tenantId);
            if (prev == null) {
                states.put(tenantId, new SandboxPruningState(tenantId, loginAt, null, null, null, null, null, null, null, null, null, null));
            } else if (prev.lastLoginAt() == null || prev.lastLoginAt().isBefore(loginAt)) {
                states.put(tenantId, new SandboxPruningState(tenantId, loginAt, null,
                        prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                        prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                        prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt()));
            }
        }

        @Override
        public boolean tryClaim(String tenantId, String claimToken, Instant now, Instant expiresAt) {
            Instant existingExp = claimExpires.get(tenantId);
            if (existingExp != null && existingExp.isAfter(now)) {
                return false;
            }
            claimTokens.put(tenantId, claimToken);
            claimExpires.put(tenantId, expiresAt);
            return true;
        }

        @Override
        public void saveEvaluation(SandboxPruningState state, String claimToken) {
            if (claimToken.equals(claimTokens.get(state.tenantId()))) {
                states.put(state.tenantId(), state);
            }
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
