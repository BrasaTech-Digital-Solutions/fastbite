package es.brasatech.fastbite.application.platform;

import es.brasatech.fastbite.application.tenant.AdminExceptionService;
import es.brasatech.fastbite.application.tenant.AdminExceptionStore;
import es.brasatech.fastbite.application.tenant.LocationLifecycleService;
import es.brasatech.fastbite.application.tenant.TenantDeletionPort;
import es.brasatech.fastbite.application.tenant.TenantLifecyclePort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.tenant.TenantProvisionerPort;
import es.brasatech.fastbite.application.tenant.TenantRegistrationPort;
import es.brasatech.fastbite.application.tenant.TenantSignupService;
import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;
import es.brasatech.fastbite.domain.tenant.PendingOwnerDeletion;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OwnerDeletionServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");

    private OwnerDeletionPort ownerDeletionPort;
    private TenantLocationService locations;
    private TenantDeletionPort deletionPort;
    private LocationLifecycleService locationLifecycle;
    private InMemoryAdminExceptionStore exceptionStore;
    private AdminExceptionService realAdminExceptions;
    private AdminAuditPort auditPort;
    private SandboxLinkPort sandboxLink;
    private InMemoryPendingOwnerSyncPort pendingSyncPort;
    private SandboxOwnerDeletionSyncService syncService;
    private OwnerDeletionService service;
    private Clock clock;

    @BeforeEach
    void setUp() {
        clock = Clock.fixed(NOW, ZoneOffset.UTC);
        ownerDeletionPort = mock(OwnerDeletionPort.class);
        locations = mock(TenantLocationService.class);
        deletionPort = mock(TenantDeletionPort.class);
        locationLifecycle = mock(LocationLifecycleService.class);
        auditPort = mock(AdminAuditPort.class);
        sandboxLink = mock(SandboxLinkPort.class);
        pendingSyncPort = new InMemoryPendingOwnerSyncPort();
        exceptionStore = new InMemoryAdminExceptionStore();

        PlatformEnvironment prod = new PlatformEnvironment("production");
        PlatformLink linkedProd = new PlatformLink(prod, "https://sandbox.example", "", "0123456789abcdef0123456789abcdef", false);
        PlatformAdmins admins = new PlatformAdmins("brasatech");

        realAdminExceptions = new AdminExceptionService(exceptionStore, admins, prod, locations, null, null, clock);
        syncService = new SandboxOwnerDeletionSyncService(prod, linkedProd, sandboxLink, pendingSyncPort, clock);
        service = new OwnerDeletionService(
                ownerDeletionPort, locations, deletionPort, locationLifecycle,
                realAdminExceptions, auditPort, syncService, prod, admins, clock, "Europe/Madrid");

        when(ownerDeletionPort.ownerExists("alice")).thenReturn(true);
        when(ownerDeletionPort.findPending("alice")).thenReturn(Optional.empty());
        when(locationLifecycle.undoDays()).thenReturn(7);
        when(deletionPort.isProtectedTenant(anyString())).thenReturn(false);
        when(deletionPort.hasFiscalOrPaidActivity(anyString())).thenReturn(false);
        when(deletionPort.hasOrdersInProgressToday(anyString(), any(), any())).thenReturn(false);
    }

    @Test
    void requestDeletionRefusedWhenAnyLocationHasFiscalActivity() {
        TenantLocation loc = new TenantLocation("1", "alice", "bistro", "RESTAURANT", null);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(loc));
        when(deletionPort.hasFiscalOrPaidActivity("bistro")).thenReturn(true);

        OwnerDeletionService.RequestResult res = service.requestDeletion("brasatech", "alice", "Support request", "es");

        assertThat(res.outcome()).isEqualTo(OwnerDeletionService.RequestResult.Outcome.HAS_FISCAL_ACTIVITY);
        verify(ownerDeletionPort, never()).scheduleDeletion(any(), any(), any(), any(), any());
        verify(locationLifecycle, never()).deleteOnBehalf(any(), any(), any(), any());
    }

    @Test
    void requestAndEraseRefusedWhenOwnerHasRealOwnerLevelLegalHold() {
        // Real AdminExceptionService with OWNER-level LEGAL_HOLD (even with 0 locations!)
        realAdminExceptions.createException(
                AdminExceptionType.LEGAL_HOLD, AdminExceptionTargetType.OWNER, "alice",
                null, "Audit preservation", null, "brasatech");
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of());

        OwnerDeletionService.RequestResult res = service.requestDeletion("brasatech", "alice", "Support request", "es");
        assertThat(res.outcome()).isEqualTo(OwnerDeletionService.RequestResult.Outcome.LEGAL_HOLD);
        verify(ownerDeletionPort, never()).scheduleDeletion(any(), any(), any(), any(), any());

        // Erase also respects real owner-level legal hold
        PendingOwnerDeletion due = new PendingOwnerDeletion(
                "alice", "brasatech", "reason", NOW.minus(8, ChronoUnit.DAYS), NOW.minus(1, ChronoUnit.HOURS), null);
        when(ownerDeletionPort.dueForErase(eq(NOW), anyInt())).thenReturn(List.of(due));
        assertThat(service.eraseDueOwners()).isEqualTo(0);
        verify(ownerDeletionPort, never()).eraseClaimedOwnerAccount(any(), any(), any());
    }

    @Test
    void requestDeletionRollsBackAlreadyHiddenLocationsWhenSecondLocationFails() {
        TenantLocation loc1 = new TenantLocation("1", "alice", "bistro1", "RESTAURANT", null);
        TenantLocation loc2 = new TenantLocation("2", "alice", "bistro2", "RESTAURANT", null);
        Instant expectedErase = NOW.plus(7, ChronoUnit.DAYS);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(loc1, loc2));
        when(locationLifecycle.deleteOnBehalf("brasatech", "bistro1", "Close account", "es"))
                .thenReturn(new LocationLifecycleService.OnBehalfResult(
                        LocationLifecycleService.OnBehalfResult.Outcome.DELETED, null, expectedErase));
        when(locationLifecycle.deleteOnBehalf("brasatech", "bistro2", "Close account", "es"))
                .thenReturn(new LocationLifecycleService.OnBehalfResult(
                        LocationLifecycleService.OnBehalfResult.Outcome.ORDERS_IN_PROGRESS, null, null));
        when(locationLifecycle.undoDelete("alice", "bistro1"))
                .thenReturn(new LocationLifecycleService.UndoResult(LocationLifecycleService.UndoResult.Outcome.RESTORED, null));

        OwnerDeletionService.RequestResult res = service.requestDeletion("brasatech", "alice", "Close account", "es");

        assertThat(res.outcome()).isEqualTo(OwnerDeletionService.RequestResult.Outcome.ORDERS_IN_PROGRESS);
        verify(locationLifecycle).undoDelete("alice", "bistro1");
        verify(ownerDeletionPort, never()).scheduleDeletion(any(), any(), any(), any(), any());
        verify(auditPort).record(eq("brasatech"), eq("OWNER_DELETE_ROLLBACK"), eq("alice"), eq(null),
                eq("hidden=1"), anyString(), eq("Close account"), eq(NOW));
    }

    @Test
    void happyPathHidesLocationsSchedulesAuditsAndQueuesSandboxRetryOnFailure() {
        TenantLocation loc = new TenantLocation("1", "alice", "bistro", "RESTAURANT", null);
        Instant expectedErase = NOW.plus(7, ChronoUnit.DAYS);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(loc));
        when(locationLifecycle.deleteOnBehalf("brasatech", "bistro", "Owner requested", "es"))
                .thenReturn(new LocationLifecycleService.OnBehalfResult(
                        LocationLifecycleService.OnBehalfResult.Outcome.DELETED, null, expectedErase));
        doThrow(new SandboxLinkPort.Unavailable("sandbox down"))
                .when(sandboxLink).propagateOwnerDeletion(eq("alice"), eq(PendingSandboxOwnerDeletionPort.Action.HIDE), any(), anyLong());

        OwnerDeletionService.RequestResult res = service.requestDeletion("brasatech", "alice", "Owner requested", "es");

        assertThat(res.outcome()).isEqualTo(OwnerDeletionService.RequestResult.Outcome.SCHEDULED);
        assertThat(res.hiddenLocations()).isEqualTo(1);
        assertThat(res.eraseAfter()).isEqualTo(expectedErase);
        verify(ownerDeletionPort).scheduleDeletion("alice", "brasatech", "Owner requested", NOW, expectedErase);
        verify(auditPort).record(eq("brasatech"), eq("OWNER_DELETE_REQUEST"), eq("alice"), eq(null),
                anyString(), anyString(), eq("Owner requested"), eq(NOW));
        assertThat(pendingSyncPort.countPending()).isEqualTo(1L);
    }

    @Test
    void undoDeletionReturnsExpiredWhenConditionalCancelFails() {
        Instant eraseAfter = NOW.plus(5, ChronoUnit.DAYS);
        when(ownerDeletionPort.findPending("alice")).thenReturn(Optional.of(
                new PendingOwnerDeletion("alice", "brasatech", "reason", NOW.minus(2, ChronoUnit.DAYS), eraseAfter, null)));
        when(ownerDeletionPort.cancelDeletion("alice", NOW)).thenReturn(false);

        OwnerDeletionService.UndoResult res = service.undoDeletion("brasatech", "alice", "Too late");

        assertThat(res.outcome()).isEqualTo(OwnerDeletionService.UndoResult.Outcome.UNDO_WINDOW_EXPIRED);
        verify(locationLifecycle, never()).undoDelete(any(), any());
    }

    @Test
    void undoDeletionRestoresLocationsCancelsScheduleAndPropagatesUndo() {
        Instant eraseAfter = NOW.plus(5, ChronoUnit.DAYS);
        when(ownerDeletionPort.findPending("alice")).thenReturn(Optional.of(
                new PendingOwnerDeletion("alice", "brasatech", "reason", NOW.minus(2, ChronoUnit.DAYS), eraseAfter, null)));
        when(ownerDeletionPort.cancelDeletion("alice", NOW)).thenReturn(true);
        TenantLocation hidden = new TenantLocation("1", "alice", "bistro", "RESTAURANT", null, null, false, false, null,
                NOW.minus(2, ChronoUnit.DAYS), eraseAfter);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(hidden));
        when(locationLifecycle.undoDelete("alice", "bistro"))
                .thenReturn(new LocationLifecycleService.UndoResult(LocationLifecycleService.UndoResult.Outcome.RESTORED, null));

        OwnerDeletionService.UndoResult res = service.undoDeletion("brasatech", "alice", "Changed mind");

        assertThat(res.outcome()).isEqualTo(OwnerDeletionService.UndoResult.Outcome.RESTORED);
        assertThat(res.restoredLocations()).isEqualTo(1);
        verify(ownerDeletionPort).cancelDeletion("alice", NOW);
        verify(sandboxLink).propagateOwnerDeletion(eq("alice"), eq(PendingSandboxOwnerDeletionPort.Action.UNDO), eq(null), anyLong());
    }

    @Test
    void eraseDueOwnersAtomicallyErasesClaimedAccountAndPropagatesErase() {
        PendingOwnerDeletion due = new PendingOwnerDeletion(
                "alice", "brasatech", "reason", NOW.minus(8, ChronoUnit.DAYS), NOW.minus(1, ChronoUnit.HOURS), null);
        when(ownerDeletionPort.dueForErase(eq(NOW), anyInt())).thenReturn(List.of(due));
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of());
        when(ownerDeletionPort.claimForErase(eq("alice"), anyString(), eq(NOW), any())).thenReturn(true);
        when(ownerDeletionPort.eraseClaimedOwnerAccount(eq("alice"), anyString(), eq(NOW))).thenReturn(true);

        int erased = service.eraseDueOwners();

        assertThat(erased).isEqualTo(1);
        verify(ownerDeletionPort).eraseClaimedOwnerAccount(eq("alice"), anyString(), eq(NOW));
        verify(sandboxLink).propagateOwnerDeletion(eq("alice"), eq(PendingSandboxOwnerDeletionPort.Action.ERASE), eq(null), anyLong());
    }

    @Test
    void lateHideArrivingAfterUndoDoesNotLeaveSandboxPendingDelete() {
        // Simulate sandbox watermark & pending-delete state
        AtomicBoolean sandboxPendingDelete = new AtomicBoolean(false);
        AtomicLong sandboxLastUndoSeq = new AtomicLong(0L);
        List<Long> delayedHideSeq = new ArrayList<>();

        doAnswer(inv -> {
            PendingSandboxOwnerDeletionPort.Action action = inv.getArgument(1);
            long seq = inv.getArgument(3);
            if (action == PendingSandboxOwnerDeletionPort.Action.HIDE) {
                // First HIDE is "in flight" while UNDO runs and completes on sandbox
                delayedHideSeq.add(seq);
                syncService.propagate("alice", PendingSandboxOwnerDeletionPort.Action.UNDO, null);
                // Now the late HIDE lands on sandbox: sandbox checks watermark
                if (sandboxLastUndoSeq.get() == 0L || seq >= sandboxLastUndoSeq.get()) {
                    sandboxPendingDelete.set(true);
                }
            } else if (action == PendingSandboxOwnerDeletionPort.Action.UNDO) {
                sandboxLastUndoSeq.accumulateAndGet(seq, Math::max);
                sandboxPendingDelete.set(false);
            }
            return null;
        }).when(sandboxLink).propagateOwnerDeletion(eq("alice"), any(), any(), anyLong());

        syncService.propagate("alice", PendingSandboxOwnerDeletionPort.Action.HIDE, NOW.plus(7, ChronoUnit.DAYS));

        assertThat(delayedHideSeq).hasSize(1);
        assertThat(sandboxLastUndoSeq.get()).isGreaterThan(delayedHideSeq.getFirst());
        assertThat(sandboxPendingDelete.get()).isFalse();
    }

    @Test
    void retryQueueIsIdempotentAndDrainsOnSuccess() {
        doThrow(new SandboxLinkPort.Unavailable("down"))
                .doThrow(new SandboxLinkPort.Unavailable("still down"))
                .doNothing()
                .when(sandboxLink).propagateOwnerDeletion(eq("alice"), eq(PendingSandboxOwnerDeletionPort.Action.ERASE), any(), anyLong());

        assertThat(syncService.propagate("alice", PendingSandboxOwnerDeletionPort.Action.ERASE, null)).isFalse();
        assertThat(syncService.propagate("alice", PendingSandboxOwnerDeletionPort.Action.ERASE, null)).isFalse();
        assertThat(pendingSyncPort.countPending()).isEqualTo(1L);

        Clock later = Clock.fixed(NOW.plus(2, ChronoUnit.MINUTES), ZoneOffset.UTC);
        PlatformEnvironment prod = new PlatformEnvironment("production");
        PlatformLink linkedProd = new PlatformLink(prod, "https://sandbox.example", "", "0123456789abcdef0123456789abcdef", false);
        SandboxOwnerDeletionSyncService laterSync =
                new SandboxOwnerDeletionSyncService(prod, linkedProd, sandboxLink, pendingSyncPort, later);

        int delivered = laterSync.retryDue(later.instant().plusSeconds(30));
        assertThat(delivered).isEqualTo(1);
        assertThat(pendingSyncPort.countPending()).isEqualTo(0L);
        verify(sandboxLink, times(3)).propagateOwnerDeletion(eq("alice"), eq(PendingSandboxOwnerDeletionPort.Action.ERASE), eq(null), anyLong());
    }

    @Test
    void propagateWithoutPendingQueueSkipsDispatchAndReturnsFalse() {
        PlatformEnvironment prod = new PlatformEnvironment("production");
        PlatformLink linkedProd = new PlatformLink(prod, "https://sandbox.example", "", "0123456789abcdef0123456789abcdef", false);
        SandboxOwnerDeletionSyncService noQueueSync =
                new SandboxOwnerDeletionSyncService(prod, linkedProd, sandboxLink, null, clock);

        assertThat(noQueueSync.propagate("alice", PendingSandboxOwnerDeletionPort.Action.HIDE, NOW.plus(7, ChronoUnit.DAYS)))
                .isFalse();
        verify(sandboxLink, never()).propagateOwnerDeletion(any(), any(), any(), anyLong());
    }

    @Test
    void tenantSignupServiceBlocksAdditionalLocationWhileOwnerDeletionPending() {
        TenantSignupService signupService = new TenantSignupService(
                mock(TenantProvisionerPort.class),
                mock(TenantRegistrationPort.class),
                mock(TenantLifecyclePort.class));
        signupService.setOwnerDeletionPort(ownerDeletionPort);
        when(ownerDeletionPort.findPending("alice")).thenReturn(Optional.of(
                new PendingOwnerDeletion("alice", "brasatech", "reason", NOW, NOW.plus(7, ChronoUnit.DAYS), null)));

        assertThatThrownBy(() -> signupService.registerAdditionalLocation("newcafe", "alice", "RESTAURANT"))
                .isInstanceOf(LocalizedRejection.class)
                .satisfies(e -> assertThat(((LocalizedRejection) e).key()).isEqualTo("admin.owner.delete.pending_block"));
    }

    private static final class InMemoryAdminExceptionStore implements AdminExceptionStore {
        private final List<AdminException> items = new ArrayList<>();

        @Override
        public AdminException save(AdminException exception) {
            items.add(exception);
            return exception;
        }

        @Override
        public Optional<AdminException> findById(UUID id) {
            return items.stream().filter(e -> e.id().equals(id)).findFirst();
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
                    .filter(e -> e.targetType() == targetType && e.targetId().equalsIgnoreCase(targetId) && e.isActive(now))
                    .toList();
        }

        @Override
        public List<AdminException> findActiveByType(AdminExceptionType type, Instant now) {
            return items.stream()
                    .filter(e -> e.type() == type && e.isActive(now))
                    .toList();
        }

        @Override
        public boolean markRemoved(UUID id, String removedBy, Instant removedAt) {
            return items.removeIf(e -> e.id().equals(id));
        }
    }

    private static final class InMemoryPendingOwnerSyncPort implements PendingSandboxOwnerDeletionPort {
        private record Row(PendingOwnerSync sync, String claimToken) {}
        private final Map<String, Row> rows = new LinkedHashMap<>();

        @Override
        public long enqueue(String ownerUsername, Action action, Instant eraseAfter, String lastError, Instant now, Instant nextAttemptAt) {
            Row existing = rows.get(ownerUsername);
            long nextSeq = existing == null ? 1L : existing.sync().seq() + 1L;
            rows.put(ownerUsername, new Row(new PendingOwnerSync(ownerUsername, action, eraseAfter, nextSeq, 0, nextAttemptAt, lastError), null));
            return nextSeq;
        }

        @Override
        public List<PendingOwnerSync> due(Instant now, int limit) {
            List<PendingOwnerSync> out = new ArrayList<>();
            for (Row r : rows.values()) {
                if (!r.sync().nextAttemptAt().isAfter(now) && r.claimToken() == null) {
                    out.add(r.sync());
                }
            }
            return out;
        }

        @Override
        public boolean claim(String ownerUsername, String claimToken, Instant now, Instant staleBefore) {
            Row r = rows.get(ownerUsername);
            if (r == null || r.claimToken() != null) {
                return false;
            }
            rows.put(ownerUsername, new Row(r.sync(), claimToken));
            return true;
        }

        @Override
        public boolean markDone(String ownerUsername, String claimToken) {
            Row r = rows.get(ownerUsername);
            if (r != null && claimToken.equals(r.claimToken())) {
                rows.remove(ownerUsername);
                return true;
            }
            return false;
        }

        @Override
        public boolean reschedule(String ownerUsername, String claimToken, int attempts, Instant nextAttemptAt, String lastError, Instant now) {
            Row r = rows.get(ownerUsername);
            if (r != null && claimToken.equals(r.claimToken())) {
                PendingOwnerSync prev = r.sync();
                rows.put(ownerUsername, new Row(
                        new PendingOwnerSync(ownerUsername, prev.action(), prev.eraseAfter(), prev.seq(), attempts, nextAttemptAt, lastError),
                        null));
                return true;
            }
            return false;
        }

        @Override
        public long countPending() {
            return rows.size();
        }
    }
}
