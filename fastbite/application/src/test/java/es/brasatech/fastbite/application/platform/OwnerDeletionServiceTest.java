package es.brasatech.fastbite.application.platform;

import es.brasatech.fastbite.application.tenant.AdminExceptionService;
import es.brasatech.fastbite.application.tenant.LocationLifecycleService;
import es.brasatech.fastbite.application.tenant.TenantDeletionPort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.domain.tenant.AdminAuditEntry;
import es.brasatech.fastbite.domain.tenant.PendingOwnerDeletion;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
    private AdminExceptionService adminExceptions;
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
        adminExceptions = mock(AdminExceptionService.class);
        auditPort = mock(AdminAuditPort.class);
        sandboxLink = mock(SandboxLinkPort.class);
        pendingSyncPort = new InMemoryPendingOwnerSyncPort();

        PlatformEnvironment prod = new PlatformEnvironment("production");
        PlatformLink linkedProd = new PlatformLink(prod, "https://sandbox.example", "", "0123456789abcdef0123456789abcdef", false);
        PlatformAdmins admins = new PlatformAdmins("brasatech");

        syncService = new SandboxOwnerDeletionSyncService(prod, linkedProd, sandboxLink, pendingSyncPort, clock);
        service = new OwnerDeletionService(
                ownerDeletionPort, locations, deletionPort, locationLifecycle,
                adminExceptions, auditPort, syncService, prod, admins, clock, "Europe/Madrid");

        when(ownerDeletionPort.ownerExists("alice")).thenReturn(true);
        when(ownerDeletionPort.findPending("alice")).thenReturn(Optional.empty());
        when(locationLifecycle.undoDays()).thenReturn(7);
        when(deletionPort.isProtectedTenant(anyString())).thenReturn(false);
        when(deletionPort.hasFiscalOrPaidActivity(anyString())).thenReturn(false);
        when(deletionPort.hasOrdersInProgressToday(anyString(), any(), any())).thenReturn(false);
        when(adminExceptions.isUnderLegalHold(anyString(), anyString())).thenReturn(false);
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
    void requestDeletionRefusedWhenUnderLegalHold() {
        TenantLocation loc = new TenantLocation("1", "alice", "bistro", "RESTAURANT", null);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(loc));
        when(adminExceptions.isUnderLegalHold("bistro", "alice")).thenReturn(true);

        OwnerDeletionService.RequestResult res = service.requestDeletion("brasatech", "alice", "Support request", "es");

        assertThat(res.outcome()).isEqualTo(OwnerDeletionService.RequestResult.Outcome.LEGAL_HOLD);
        verify(ownerDeletionPort, never()).scheduleDeletion(any(), any(), any(), any(), any());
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
                .when(sandboxLink).propagateOwnerDeletion(eq("alice"), eq(PendingSandboxOwnerDeletionPort.Action.HIDE), any());

        OwnerDeletionService.RequestResult res = service.requestDeletion("brasatech", "alice", "Owner requested", "es");

        assertThat(res.outcome()).isEqualTo(OwnerDeletionService.RequestResult.Outcome.SCHEDULED);
        assertThat(res.hiddenLocations()).isEqualTo(1);
        assertThat(res.eraseAfter()).isEqualTo(expectedErase);
        verify(ownerDeletionPort).scheduleDeletion("alice", "brasatech", "Owner requested", NOW, expectedErase);

        verify(auditPort).record(
                eq("brasatech"),
                eq("OWNER_DELETE_REQUEST"),
                eq("alice"),
                eq(null),
                anyString(),
                anyString(),
                eq("Owner requested"),
                eq(NOW));
        assertThat(pendingSyncPort.countPending()).isEqualTo(1L);
    }

    @Test
    void undoDeletionRestoresLocationsCancelsScheduleAndPropagatesUndo() {
        Instant eraseAfter = NOW.plus(5, ChronoUnit.DAYS);
        when(ownerDeletionPort.findPending("alice")).thenReturn(Optional.of(
                new PendingOwnerDeletion("alice", "brasatech", "reason", NOW.minus(2, ChronoUnit.DAYS), eraseAfter, null)));
        TenantLocation hidden = new TenantLocation("1", "alice", "bistro", "RESTAURANT", null, null, false, false, null,
                NOW.minus(2, ChronoUnit.DAYS), eraseAfter);
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of(hidden));
        when(locationLifecycle.undoDelete("alice", "bistro"))
                .thenReturn(new LocationLifecycleService.UndoResult(LocationLifecycleService.UndoResult.Outcome.RESTORED, null));

        OwnerDeletionService.UndoResult res = service.undoDeletion("brasatech", "alice", "Changed mind");

        assertThat(res.outcome()).isEqualTo(OwnerDeletionService.UndoResult.Outcome.RESTORED);
        assertThat(res.restoredLocations()).isEqualTo(1);
        verify(ownerDeletionPort).cancelDeletion("alice");
        verify(sandboxLink).propagateOwnerDeletion("alice", PendingSandboxOwnerDeletionPort.Action.UNDO, null);
    }

    @Test
    void eraseDueOwnersErasesAccountOnceLocationsAreGoneAndPropagatesErase() {
        PendingOwnerDeletion due = new PendingOwnerDeletion(
                "alice", "brasatech", "reason", NOW.minus(8, ChronoUnit.DAYS), NOW.minus(1, ChronoUnit.HOURS), null);
        when(ownerDeletionPort.dueForErase(eq(NOW), anyInt())).thenReturn(List.of(due));
        when(locations.getLocationsByOwner("alice")).thenReturn(List.of());
        when(ownerDeletionPort.claimForErase(eq("alice"), anyString(), eq(NOW), any())).thenReturn(true);

        int erased = service.eraseDueOwners();

        assertThat(erased).isEqualTo(1);
        verify(ownerDeletionPort).eraseOwnerAccount("alice");
        verify(ownerDeletionPort).markErased("alice", NOW);
        verify(sandboxLink).propagateOwnerDeletion("alice", PendingSandboxOwnerDeletionPort.Action.ERASE, null);
    }

    @Test
    void retryQueueIsIdempotentAndDrainsOnSuccess() {
        doThrow(new SandboxLinkPort.Unavailable("down"))
                .doThrow(new SandboxLinkPort.Unavailable("still down"))
                .doNothing()
                .when(sandboxLink).propagateOwnerDeletion(eq("alice"), eq(PendingSandboxOwnerDeletionPort.Action.ERASE), any());

        assertThat(syncService.propagate("alice", PendingSandboxOwnerDeletionPort.Action.ERASE, null)).isFalse();
        // Enqueuing the same owner again coalesces idempotently to a single pending row
        assertThat(syncService.propagate("alice", PendingSandboxOwnerDeletionPort.Action.ERASE, null)).isFalse();
        assertThat(pendingSyncPort.countPending()).isEqualTo(1L);

        // Advance clock past nextAttemptAt and retry
        Clock later = Clock.fixed(NOW.plus(2, ChronoUnit.MINUTES), ZoneOffset.UTC);
        PlatformEnvironment prod = new PlatformEnvironment("production");
        PlatformLink linkedProd = new PlatformLink(prod, "https://sandbox.example", "", "0123456789abcdef0123456789abcdef", false);
        SandboxOwnerDeletionSyncService laterSync =
                new SandboxOwnerDeletionSyncService(prod, linkedProd, sandboxLink, pendingSyncPort, later);

        int delivered = laterSync.retryDue(later.instant().plusSeconds(30));
        assertThat(delivered).isEqualTo(1);
        assertThat(pendingSyncPort.countPending()).isEqualTo(0L);
        verify(sandboxLink, times(3)).propagateOwnerDeletion("alice", PendingSandboxOwnerDeletionPort.Action.ERASE, null);
    }

    private static final class InMemoryPendingOwnerSyncPort implements PendingSandboxOwnerDeletionPort {
        private final Map<String, PendingOwnerSync> rows = new LinkedHashMap<>();

        @Override
        public void enqueue(String ownerUsername, Action action, Instant eraseAfter, String lastError, Instant now, Instant nextAttemptAt) {
            rows.put(ownerUsername, new PendingOwnerSync(ownerUsername, action, eraseAfter, 1, nextAttemptAt, lastError));
        }

        @Override
        public List<PendingOwnerSync> due(Instant now, int limit) {
            List<PendingOwnerSync> out = new ArrayList<>();
            for (PendingOwnerSync r : rows.values()) {
                if (!r.nextAttemptAt().isAfter(now)) {
                    out.add(r);
                }
            }
            return out;
        }

        @Override
        public boolean claim(String ownerUsername, Instant now, Instant staleBefore) {
            return rows.containsKey(ownerUsername);
        }

        @Override
        public void markDone(String ownerUsername) {
            rows.remove(ownerUsername);
        }

        @Override
        public void reschedule(String ownerUsername, int attempts, Instant nextAttemptAt, String lastError, Instant now) {
            PendingOwnerSync prev = rows.get(ownerUsername);
            if (prev != null) {
                rows.put(ownerUsername, new PendingOwnerSync(ownerUsername, prev.action(), prev.eraseAfter(), attempts, nextAttemptAt, lastError));
            }
        }

        @Override
        public long countPending() {
            return rows.size();
        }
    }
}
