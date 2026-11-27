package es.brasatech.fastbite.application.tenant;

import es.brasatech.fastbite.application.mail.LocationLifecycleMailPort;
import es.brasatech.fastbite.application.platform.PlatformAdmins;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.platform.PlatformLink;
import es.brasatech.fastbite.application.platform.SandboxDeletionSyncService;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminExceptionServiceAndLifecycleTest {

    private static final Instant NOW = Instant.parse("2026-11-27T12:00:00Z");

    private InMemoryStore store;
    private TenantLocationService locations;
    private TenantDeletionPort deletionPort;
    private BillingPort billing;
    private SubscriptionService subscriptions;
    private TenantBackupRestorePort backups;
    private SandboxDeletionSyncService sandboxSync;
    private LocationLifecycleMailPort mailPort;
    private LocationNameHoldPort nameHolds;
    private AdminExceptionService exceptionService;
    private LocationLifecycleService lifecycle;

    @BeforeEach
    void setUp() {
        store = new InMemoryStore();
        locations = mock(TenantLocationService.class);
        deletionPort = mock(TenantDeletionPort.class);
        billing = mock(BillingPort.class);
        subscriptions = mock(SubscriptionService.class);
        backups = mock(TenantBackupRestorePort.class);
        sandboxSync = mock(SandboxDeletionSyncService.class);
        mailPort = mock(LocationLifecycleMailPort.class);
        nameHolds = mock(LocationNameHoldPort.class);

        PlatformAdmins admins = new PlatformAdmins("admin@fastbite.es");
        PlatformEnvironment prod = new PlatformEnvironment("production");
        PlatformLink link = new PlatformLink(prod, "https://sandbox.example", "", "0123456789abcdef0123456789abcdef", false);
        Clock fixedClock = Clock.fixed(NOW, ZoneOffset.UTC);

        exceptionService = new AdminExceptionService(store, admins, prod, locations, subscriptions, fixedClock);
        lifecycle = new LocationLifecycleService(
                locations, deletionPort, billing, subscriptions, backups, prod,
                link, null, sandboxSync, mailPort, nameHolds, exceptionService,
                fixedClock, "Europe/Madrid", 7, 90);

        TenantLocation bistro = new TenantLocation("1", "owner@example.com", "bistro", "RESTAURANT", "bistro.example");
        when(locations.getLocation("bistro")).thenReturn(Optional.of(bistro));
        when(locations.isOwnerOf("owner@example.com", "bistro")).thenReturn(true);
        when(locations.isClosed("bistro")).thenReturn(false);
        when(subscriptions.isClosed("bistro")).thenReturn(false);
        when(subscriptions.resolveOwnerEmail("bistro", "owner@example.com")).thenReturn(Optional.of("owner@example.com"));
        when(deletionPort.isProtectedTenant("bistro")).thenReturn(false);
        when(deletionPort.hasOrdersInProgressToday(eq("bistro"), any(), any())).thenReturn(false);
        when(deletionPort.hasFiscalOrPaidActivity("bistro")).thenReturn(false);
    }

    @Test
    void legalHoldPerLocationBlocksDeleteCloseAndEraseWhileUndoStillWorksAndRemovalRestoresNormal() {
        AdminException hold = exceptionService.createException(
                AdminExceptionType.LEGAL_HOLD, AdminExceptionTargetType.LOCATION, "bistro",
                null, "Tax inspection hold", null, "admin@fastbite.es");

        assertThat(lifecycle.deleteLocation("owner@example.com", "bistro", "bistro", "es").outcome())
                .isEqualTo(LocationLifecycleService.DeleteResult.Outcome.LEGAL_HOLD);
        assertThat(lifecycle.closeLocation("owner@example.com", "bistro", "bistro", "es").outcome())
                .isEqualTo(LocationLifecycleService.CloseResult.Outcome.LEGAL_HOLD);

        // Even if already pending delete, erase job skips it while legal hold is active
        TenantLocation pending = new TenantLocation("1", "owner@example.com", "bistro", "RESTAURANT", null,
                null, false, false, null, NOW.minus(10, ChronoUnit.DAYS), NOW.minus(1, ChronoUnit.DAYS));
        when(locations.findDueForErase(NOW)).thenReturn(List.of(pending));
        assertThat(lifecycle.eraseDueLocations()).isZero();
        verify(deletionPort, never()).deleteTenantCompletely("bistro");

        // Undo is still allowed under legal hold (when within undo window)
        TenantLocation pendingUndoable = new TenantLocation("1", "owner@example.com", "bistro", "RESTAURANT", null,
                null, false, false, null, NOW.minus(1, ChronoUnit.DAYS), NOW.plus(5, ChronoUnit.DAYS));
        when(locations.getLocation("bistro")).thenReturn(Optional.of(pendingUndoable));
        assertThat(lifecycle.undoDelete("owner@example.com", "bistro").outcome())
                .isEqualTo(LocationLifecycleService.UndoResult.Outcome.RESTORED);

        // Removing legal hold restores normal delete and erase while keeping full history
        exceptionService.removeException(hold.id(), "admin@fastbite.es");
        assertThat(store.findAll()).hasSize(1);
        assertThat(store.findAll().getFirst().removedBy()).isEqualTo("admin@fastbite.es");
        assertThat(store.findAll().getFirst().removedAt()).isEqualTo(NOW);

        TenantLocation active = new TenantLocation("1", "owner@example.com", "bistro", "RESTAURANT", "bistro.example");
        when(locations.getLocation("bistro")).thenReturn(Optional.of(active));
        assertThat(lifecycle.deleteLocation("owner@example.com", "bistro", "bistro", "es").outcome())
                .isEqualTo(LocationLifecycleService.DeleteResult.Outcome.DELETED);
    }

    @Test
    void legalHoldAndPruningExemptionPerOwnerCoverExistingAndFutureLocations() {
        exceptionService.createException(
                AdminExceptionType.LEGAL_HOLD, AdminExceptionTargetType.OWNER, "owner@example.com",
                null, "Account-wide dispute", null, "admin@fastbite.es");

        // Covers existing location AND a brand-new future location for the same owner
        assertThat(exceptionService.isUnderLegalHold("bistro", "owner@example.com")).isTrue();
        assertThat(exceptionService.isUnderLegalHold("future-shop", "owner@example.com")).isTrue();
        assertThat(exceptionService.isPruningExempt("future-shop", "owner@example.com")).isTrue();
        assertThat(exceptionService.effectivePruningDays("future-shop", "owner@example.com", 90)).isEmpty();
        assertThat(exceptionService.isUnderLegalHold("other-shop", "other@example.com")).isFalse();
    }

    @Test
    void pruningExemptionSupportsCustomDaysAndExpiry() {
        AdminException customDays = exceptionService.createException(
                AdminExceptionType.PRUNING_EXEMPT, AdminExceptionTargetType.LOCATION, "bistro",
                365, "Seasonal restaurant", NOW.plus(30, ChronoUnit.DAYS), "admin@fastbite.es");

        assertThat(exceptionService.isPruningExempt("bistro", "owner@example.com")).isFalse();
        assertThat(exceptionService.effectivePruningDays("bistro", "owner@example.com", 90))
                .isEqualTo(OptionalInt.of(365));

        exceptionService.removeException(customDays.id(), "admin@fastbite.es");
        assertThat(exceptionService.effectivePruningDays("bistro", "owner@example.com", 90))
                .isEqualTo(OptionalInt.of(90));
    }

    @Test
    void undoWindowAndNameHoldOverridesApplyAtHideAndEraseAndRemovalRestoresDefaults() {
        AdminException undoEx = exceptionService.createException(
                AdminExceptionType.UNDO_WINDOW_DAYS, AdminExceptionTargetType.LOCATION, "bistro",
                30, "Enterprise agreement", null, "admin@fastbite.es");
        AdminException holdEx = exceptionService.createException(
                AdminExceptionType.NAME_HOLD_DAYS, AdminExceptionTargetType.LOCATION, "bistro",
                180, "Brand protection", null, "admin@fastbite.es");

        LocationLifecycleService.DeleteResult del = lifecycle.deleteLocation("owner@example.com", "bistro", "bistro", "es");
        assertThat(del.outcome()).isEqualTo(LocationLifecycleService.DeleteResult.Outcome.DELETED);
        assertThat(del.eraseAfter()).isEqualTo(NOW.plus(30, ChronoUnit.DAYS));

        TenantLocation due = new TenantLocation("1", "owner@example.com", "bistro", "RESTAURANT", null,
                null, false, false, null, NOW.minus(31, ChronoUnit.DAYS), NOW.minus(1, ChronoUnit.DAYS));
        when(locations.findDueForErase(NOW)).thenReturn(List.of(due));
        when(locations.claimForErase(eq("bistro"), eq(NOW), any())).thenReturn(true);
        assertThat(lifecycle.eraseDueLocations()).isEqualTo(1);
        verify(nameHolds).hold("bistro", "owner@example.com", NOW.plus(180, ChronoUnit.DAYS), NOW);

        // Removing restores defaults (7 and 90)
        exceptionService.removeException(undoEx.id(), "admin@fastbite.es");
        exceptionService.removeException(holdEx.id(), "admin@fastbite.es");
        assertThat(lifecycle.effectiveUndoDays("bistro")).isEqualTo(7);
        assertThat(lifecycle.effectiveNameHoldDays("bistro")).isEqualTo(90);
    }

    @Test
    void deleteOnBehalfFollowsOwnerRulesAndSendsSupportEmail() {
        // 1. Refused when orders in progress
        when(deletionPort.hasOrdersInProgressToday(eq("bistro"), any(), any())).thenReturn(true);
        assertThat(lifecycle.deleteOnBehalf("admin@fastbite.es", "bistro", "Support ticket #42", "es").outcome())
                .isEqualTo(LocationLifecycleService.OnBehalfResult.Outcome.ORDERS_IN_PROGRESS);
        when(deletionPort.hasOrdersInProgressToday(eq("bistro"), any(), any())).thenReturn(false);

        // 2. Without fiscal activity -> hides with undo + syncs sandbox + emails owner as support + records audit
        LocationLifecycleService.OnBehalfResult deleted = lifecycle.deleteOnBehalf(
                "admin@fastbite.es", "bistro", "Owner requested via phone #42", "es");
        assertThat(deleted.outcome()).isEqualTo(LocationLifecycleService.OnBehalfResult.Outcome.DELETED);
        assertThat(deleted.eraseAfter()).isEqualTo(NOW.plus(7, ChronoUnit.DAYS));
        verify(sandboxSync).hideNowOrEnqueue("bistro", "owner@example.com", NOW.plus(7, ChronoUnit.DAYS));
        verify(mailPort).sendLocationLifecycleNotice(
                "owner@example.com", "bistro",
                LocationLifecycleMailPort.Action.DELETED, LocationLifecycleMailPort.Scope.BOTH,
                NOW, NOW.plus(7, ChronoUnit.DAYS), "es", true);
        assertThat(store.findAll()).anyMatch(e ->
                e.type() == AdminExceptionType.ADMIN_DELETE_ON_BEHALF
                        && "bistro".equals(e.targetId())
                        && "admin@fastbite.es".equals(e.createdBy()));

        // 3. Hard limit: with fiscal activity -> closes permanently instead of erasing!
        when(deletionPort.hasFiscalOrPaidActivity("bistro")).thenReturn(true);
        LocationLifecycleService.OnBehalfResult closed = lifecycle.deleteOnBehalf(
                "admin@fastbite.es", "bistro", "Owner requested closure #99", "en");
        assertThat(closed.outcome()).isEqualTo(LocationLifecycleService.OnBehalfResult.Outcome.CLOSED);
        verify(deletionPort, never()).deleteTenantCompletely("bistro");
        verify(billing).closeLocationData("bistro", NOW);
        verify(mailPort).sendLocationLifecycleNotice(
                "owner@example.com", "bistro",
                LocationLifecycleMailPort.Action.CLOSED, LocationLifecycleMailPort.Scope.BOTH,
                NOW, null, "en", true);
    }

    @Test
    void nonAdminCannotCreateOrRemoveExceptions() {
        assertThatThrownBy(() -> exceptionService.createException(
                AdminExceptionType.LEGAL_HOLD, AdminExceptionTargetType.LOCATION, "bistro",
                null, "Unauthorized", null, "owner@example.com"))
                .isInstanceOf(IllegalArgumentException.class);
        verify(mailPort, never()).sendLocationLifecycleNotice(any(), any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    private static final class InMemoryStore implements AdminExceptionStore {
        private final List<AdminException> items = new ArrayList<>();

        @Override
        public AdminException save(AdminException exception) {
            items.add(0, exception);
            return exception;
        }

        @Override
        public Optional<AdminException> findById(UUID id) {
            return items.stream().filter(e -> e.id().equals(id)).findFirst();
        }

        @Override
        public boolean markRemoved(UUID id, String removedBy, Instant removedAt) {
            for (int i = 0; i < items.size(); i++) {
                AdminException e = items.get(i);
                if (e.id().equals(id) && e.removedAt() == null) {
                    items.set(i, new AdminException(
                            e.id(), e.type(), e.targetType(), e.targetId(), e.intValue(),
                            e.reason(), e.createdBy(), e.createdAt(), e.expiresAt(),
                            removedBy, removedAt));
                    return true;
                }
            }
            return false;
        }

        @Override
        public List<AdminException> findAll() {
            return List.copyOf(items);
        }

        @Override
        public List<AdminException> findActive(Instant now) {
            return items.stream().filter(e -> e.isActive(now)).toList();
        }

        @Override
        public List<AdminException> findActiveForTarget(AdminExceptionTargetType targetType, String targetId, Instant now) {
            return items.stream()
                    .filter(e -> e.targetType() == targetType
                            && e.targetId().equalsIgnoreCase(targetId)
                            && e.isActive(now))
                    .toList();
        }

        @Override
        public List<AdminException> findActiveByType(AdminExceptionType type, Instant now) {
            return items.stream()
                    .filter(e -> e.type() == type && e.isActive(now))
                    .toList();
        }
    }
}
