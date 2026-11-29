package es.brasatech.fastbite.application.platform;

import es.brasatech.fastbite.application.mail.AccountMailOutboxService;
import es.brasatech.fastbite.application.office.OwnerEmailPort;
import es.brasatech.fastbite.application.office.OwnerEmailService;
import es.brasatech.fastbite.application.tenant.AdminExceptionService;
import es.brasatech.fastbite.application.tenant.AdminExceptionStore;
import es.brasatech.fastbite.application.tenant.BillingPort;
import es.brasatech.fastbite.application.tenant.LocationLifecycleService;
import es.brasatech.fastbite.application.tenant.PendingSignupService;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.SandboxPruningStore;
import es.brasatech.fastbite.application.tenant.SubscriptionService;
import es.brasatech.fastbite.application.tenant.TenantBackupRestorePort;
import es.brasatech.fastbite.application.tenant.TenantDeletionPort;
import es.brasatech.fastbite.application.tenant.TenantLocationService;
import es.brasatech.fastbite.application.tenant.TenantRegistrationPort;
import es.brasatech.fastbite.application.tenant.TenantSignupService;
import es.brasatech.fastbite.domain.tenant.AdminException;
import es.brasatech.fastbite.domain.tenant.AdminExceptionTargetType;
import es.brasatech.fastbite.domain.tenant.AdminExceptionType;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettings;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;
import es.brasatech.fastbite.domain.tenant.TenantLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SyncAuditApplicationTest {

    private static final Instant T0 = Instant.parse("2026-07-01T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(T0, ZoneOffset.UTC);
    private static final PlatformEnvironment PROD = new PlatformEnvironment("production");
    private static final PlatformEnvironment SANDBOX = new PlatformEnvironment("sandbox");

    private static TenantLocation loc(String id, String owner, String tenant) {
        return new TenantLocation(id, owner, tenant, "RESTAURANT", null);
    }

    private static TenantLocation pendingLoc(String id, String owner, String tenant, Instant pendingAt, Instant eraseAfter) {
        return new TenantLocation(id, owner, tenant, "FREE", null, null, false, false, null, pendingAt, eraseAfter);
    }

    @Test
    void linkedLocationReceiveAndEmailVerifyAndSandboxEntrySyncOwnerContact() {
        TenantLocationService locations = mock(TenantLocationService.class);
        TenantRegistrationPort registration = mock(TenantRegistrationPort.class);
        TenantSignupService signup = mock(TenantSignupService.class);
        when(locations.getLocation("bistro")).thenReturn(Optional.empty());
        doThrow(new IllegalArgumentException("missing")).when(registration).requireActiveOwner("ana");
        LinkedLocationService linkedLocationService = new LinkedLocationService(locations, registration, signup);

        linkedLocationService.receive(new SandboxLinkPort.LinkedLocation(
                "bistro", "ana", "Ana", "RESTAURANT", "ana@example.test", T0, "es"), "hash");
        verify(registration).syncOwnerContact("ana", "Ana", "ana@example.test", T0, "es");

        // Best-effort: a syncOwnerContact failure MUST NOT fail sandbox provisioning
        doThrow(new RuntimeException("unique violation")).when(registration)
                .syncOwnerContact(eq("ana"), any(), any(), any(), any());
        when(locations.getLocation("bistro")).thenReturn(Optional.of(loc("1", "ana", "bistro")));
        linkedLocationService.receive(new SandboxLinkPort.LinkedLocation(
                "bistro", "ana", "Ana", "RESTAURANT", "ana@example.test", T0, "es"), "hash");

        OwnerEmailPort ownerEmails = mock(OwnerEmailPort.class);
        PendingSignupService pendingSignup = mock(PendingSignupService.class);
        AccountMailOutboxService mailOutbox = mock(AccountMailOutboxService.class);
        SandboxLinkPort sandboxLink = mock(SandboxLinkPort.class);
        PlatformLink linkedProd = new PlatformLink(PROD, "https://sandbox.example", "", "s".repeat(32), false);
        when(ownerEmails.verify(anyString(), eq(T0))).thenReturn(Optional.of("u-1"));
        when(ownerEmails.findContactById("u-1")).thenReturn(Optional.of(
                new OwnerEmailPort.OwnerContact("ana", "Ana", "new@example.test", T0, "es")));

        OwnerEmailService emailService = new OwnerEmailService(ownerEmails, pendingSignup, mailOutbox, FIXED_CLOCK, linkedProd, sandboxLink);
        assertThat(emailService.verify("a".repeat(43))).isTrue();
        verify(sandboxLink).syncOwnerProfile("ana", "Ana", "new@example.test", T0, "es");
    }

    @Test
    void eraseThenRecreateDefersProvisioningUntilPendingEraseCompletes() {
        SandboxProvisioningPort queue = mock(SandboxProvisioningPort.class);
        SandboxLinkPort sandbox = mock(SandboxLinkPort.class);
        PendingSandboxDeletionPort pendingDeletions = mock(PendingSandboxDeletionPort.class);
        PlatformLink link = new PlatformLink(PROD, "https://sandbox.example", "", "s".repeat(32), false);
        SandboxProvisioningPort.Entry entry = new SandboxProvisioningPort.Entry(
                "bistro", "ana", "Ana", "RESTAURANT", SandboxProvisioningPort.State.PENDING, 0, null, T0);
        when(queue.due(eq(T0), anyInt())).thenReturn(List.of(entry));
        when(queue.find("bistro")).thenReturn(Optional.of(entry));
        when(pendingDeletions.find("bistro")).thenReturn(Optional.of(
                new PendingSandboxDeletionPort.PendingDeletion("bistro", "ana", PendingSandboxDeletionPort.Action.ERASE, 1, T0, "down")));

        SandboxProvisioningService service = new SandboxProvisioningService(
                queue, sandbox, PROD, link, FIXED_CLOCK, d -> {}, pendingDeletions);
        assertThat(service.sendDue()).isZero();
        assertThat(service.ensure("bistro", "ana")).isFalse();
        verify(sandbox, never()).provision(any());
    }

    @Test
    void createThenHideDefersHideWhileProvisioningIsPending() {
        PlatformLink link = new PlatformLink(PROD, "https://sandbox.example", "", "s".repeat(32), false);
        SandboxLinkPort sandboxLink = mock(SandboxLinkPort.class);
        PendingSandboxDeletionPort pending = mock(PendingSandboxDeletionPort.class);
        SandboxProvisioningPort provisioningQueue = mock(SandboxProvisioningPort.class);
        when(provisioningQueue.find("bistro")).thenReturn(Optional.of(
                new SandboxProvisioningPort.Entry("bistro", "ana", "Ana", "RESTAURANT",
                        SandboxProvisioningPort.State.PENDING, 0, null, T0)));

        SandboxDeletionSyncService sync = new SandboxDeletionSyncService(
                link, sandboxLink, pending, null, provisioningQueue, FIXED_CLOCK);
        assertThat(sync.hideNowOrEnqueue("bistro", "ana", T0.plus(7, ChronoUnit.DAYS))).isFalse();
        verify(sandboxLink, never()).hideSandboxLocation(anyString(), anyString(), any());
        verify(pending).enqueue(eq("bistro"), eq("ana"), eq(PendingSandboxDeletionPort.Action.HIDE), anyString(), eq(T0), any());
    }

    @Test
    void restoreWhenSandboxReportsAbsentReEnqueuesSandboxProvisioning() {
        PlatformLink link = new PlatformLink(PROD, "https://sandbox.example", "", "s".repeat(32), false);
        SandboxLinkPort sandboxLink = mock(SandboxLinkPort.class);
        PendingSandboxDeletionPort pending = mock(PendingSandboxDeletionPort.class);
        SandboxProvisioningPort provisioningQueue = mock(SandboxProvisioningPort.class);
        when(provisioningQueue.find("bistro")).thenReturn(Optional.of(
                new SandboxProvisioningPort.Entry("bistro", "ana", "Ana", "RESTAURANT",
                        SandboxProvisioningPort.State.DONE, 0, null, T0)));
        when(sandboxLink.restoreSandboxLocationAndReportPresence("bistro", "ana")).thenReturn(false);

        SandboxDeletionSyncService sync = new SandboxDeletionSyncService(
                link, sandboxLink, pending, null, provisioningQueue, FIXED_CLOCK);
        assertThat(sync.restoreNowOrEnqueue("bistro", "ana")).isTrue();
        verify(provisioningQueue).resetToPending("bistro", "ana", T0);
    }

    @Test
    void adminExceptionNormalizesLocationTargetToLowercase() {
        AdminExceptionStore store = mock(AdminExceptionStore.class);
        when(store.save(any())).thenAnswer(inv -> inv.getArgument(0));
        TenantLocationService locations = mock(TenantLocationService.class);
        when(locations.getLocation("mybistro")).thenReturn(Optional.of(loc("1", "ana", "mybistro")));
        AdminExceptionService svc = new AdminExceptionService(
                store, new PlatformAdmins("brasatech"), PROD, locations, null, FIXED_CLOCK);
        AdminException saved = svc.createException(
                AdminExceptionType.LEGAL_HOLD, AdminExceptionTargetType.LOCATION, "  MyBistro  ",
                null, "Audit hold", null, "brasatech");
        assertThat(saved.targetId()).isEqualTo("mybistro");
    }

    @Test
    void sandboxPruningSkipsClosedAndLegalHoldProductionLocationsAndSyncsCleanSandbox() {
        SandboxPruningStore store = mock(SandboxPruningStore.class);
        TenantLocationService locations = mock(TenantLocationService.class);
        TenantDeletionPort deletionPort = mock(TenantDeletionPort.class);
        SandboxLinkPort sandboxLink = mock(SandboxLinkPort.class);
        TenantBackupRestorePort backupPort = mock(TenantBackupRestorePort.class);
        PlatformLink linkedSandbox = new PlatformLink(SANDBOX, "https://prod.example", "", "s".repeat(32), false);

        when(store.loadSettings()).thenReturn(new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "admin", T0));
        when(store.claimBatch(anyString(), any(), any(), any(), anyInt())).thenReturn(List.of("closedloc", "heldloc"));
        when(locations.getAllLocations()).thenReturn(List.of(
                loc("1", "ana", "closedloc"),
                loc("2", "ana", "heldloc")));
        when(sandboxLink.fetchProductionLocationStatusForPruning("closedloc", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, true, true, false, false, null, false, false));
        when(sandboxLink.fetchProductionLocationStatusForPruning("heldloc", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false, false, null, true, false));

        SandboxPruningService svc = new SandboxPruningService(
                store, locations, deletionPort, null, null, SANDBOX, linkedSandbox,
                sandboxLink, new PlatformAdmins("admin"), FIXED_CLOCK, true, backupPort, null);
        SandboxPruningService.RunSummary summary = svc.runBatch();
        assertThat(summary.dropped()).isZero();
        assertThat(summary.archived()).isZero();
        assertThat(summary.skippedExempt()).isEqualTo(1);
        verify(deletionPort, never()).dropTenantDataKeepMapping(anyString());

        // syncFromProductionIfClean: syncs when hash differs under wake lease, skips when unchanged, concurrent entries -> 1 import
        SandboxPruningState cleanState = new SandboxPruningState(
                "cleanloc", T0, null, null, null, null, null, null,
                null, null, null, null, null, T0, "hash-v1", null, null, null, null, null, null, false, null, null, null, null, null);
        when(store.findState("cleanloc")).thenReturn(Optional.of(cleanState));
        when(store.claimSyncWake(eq("cleanloc"), anyString(), any(), any())).thenReturn(true, false, true);
        when(store.renewWake(eq("cleanloc"), anyString(), any())).thenReturn(true);
        when(backupPort.computeProductionBundleHash("cleanloc")).thenReturn("hash-v1");
        when(backupPort.computeProductionBundleHash(any(InputStream.class))).thenReturn("hash-v2");
        when(sandboxLink.fetchProductionSetupBundleHash("cleanloc", "ana"))
                .thenReturn(Optional.of("hash-v2"), Optional.of("hash-v1"));
        when(sandboxLink.streamProductionSetupBundle(eq("cleanloc"), eq("ana"), anyLong()))
                .thenReturn(new ByteArrayInputStream("zip-bytes".getBytes(StandardCharsets.UTF_8)));

        // First entry with changed production hash -> imports once
        assertThat(svc.syncFromProductionIfClean("cleanloc", "ana")).isTrue();
        verify(backupPort).importProductionBundle(eq("cleanloc"), any());
        verify(store).recordPromotedBundleHash("cleanloc", "hash-v2");

        // Concurrent entry while wake lease is held (claimSyncWake returns false) -> NO second import
        assertThat(svc.syncFromProductionIfClean("cleanloc", "ana")).isFalse();

        // Second entry with NO production change (remote hash matches lastPromotedBundleHash) -> NO download/import
        assertThat(svc.syncFromProductionIfClean("cleanloc", "ana")).isFalse();
        verify(sandboxLink).streamProductionSetupBundle(eq("cleanloc"), eq("ana"), anyLong());

        // J62: sandbox-only non-owner staff counts as unpromoted changes -> not auto-overwritten, archived instead of dropped
        when(deletionPort.hasNonOwnerStaff("cleanloc")).thenReturn(true);
        assertThat(svc.syncFromProductionIfClean("cleanloc", "ana")).isFalse();
    }

    @Test
    void exceptionSyncRetriesLocationAbsentOnlyWhileProvisioningIsPending() {
        PlatformLink link = new PlatformLink(PROD, "https://sandbox.example", "", "s".repeat(32), false);
        SandboxLinkPort sandboxLink = mock(SandboxLinkPort.class);
        PendingSandboxExceptionSyncPort pending = mock(PendingSandboxExceptionSyncPort.class);
        AdminExceptionStore store = mock(AdminExceptionStore.class);
        SandboxProvisioningPort provisioningQueue = mock(SandboxProvisioningPort.class);

        AdminException ex = new AdminException(UUID.randomUUID(), AdminExceptionType.LEGAL_HOLD,
                AdminExceptionTargetType.LOCATION, "bistro", null, "Hold", "admin", T0, null, null, null);
        doThrow(new SandboxLinkPort.Unavailable(SandboxLinkPort.Reason.LOCATION_ABSENT, "409 location_absent"))
                .when(sandboxLink).mirrorExceptionCreate(ex);

        SandboxExceptionSyncService sync = new SandboxExceptionSyncService(
                link, sandboxLink, pending, store, provisioningQueue, FIXED_CLOCK);

        // When provisioning is PENDING -> enqueues retry
        when(provisioningQueue.find("bistro")).thenReturn(Optional.of(
                new SandboxProvisioningPort.Entry("bistro", "ana", "Ana", "RESTAURANT",
                        SandboxProvisioningPort.State.PENDING, 0, null, T0)));
        assertThat(sync.mirrorCreateNowOrEnqueue(ex)).isFalse();
        verify(pending).enqueue(eq(ex.id()), eq(PendingSandboxExceptionSyncPort.Action.UPSERT), anyString(), eq(T0), any());

        // When provisioning is DONE / absent -> marks done (no endless retry)
        when(provisioningQueue.find("bistro")).thenReturn(Optional.empty());
        assertThat(sync.mirrorCreateNowOrEnqueue(ex)).isFalse();
        verify(pending).markDone(ex.id());
    }

    @Test
    void sandboxSessionInvalidationNoOpInStandaloneAndRetriesInLinkedProduction() {
        SandboxLinkPort sandboxLink = mock(SandboxLinkPort.class);
        PendingSandboxSessionInvalidationPort pending = mock(PendingSandboxSessionInvalidationPort.class);

        // Standalone: never calls sandbox
        PlatformLink standalone = new PlatformLink(PROD, "", "", "", true);
        SandboxSessionInvalidationService standaloneSvc = new SandboxSessionInvalidationService(
                standalone, sandboxLink, pending, FIXED_CLOCK);
        assertThat(standaloneSvc.invalidateNowOrEnqueue("ana")).isFalse();
        verify(sandboxLink, never()).invalidateSandboxOwnerSessions(anyString());

        // Linked production: failure queues retry, retry succeeds
        PlatformLink linked = new PlatformLink(PROD, "https://sandbox.example", "", "s".repeat(32), false);
        SandboxSessionInvalidationService linkedSvc = new SandboxSessionInvalidationService(
                linked, sandboxLink, pending, FIXED_CLOCK);
        doThrow(new SandboxLinkPort.Unavailable("down")).doNothing()
                .when(sandboxLink).invalidateSandboxOwnerSessions("ana");
        assertThat(linkedSvc.invalidateNowOrEnqueue("ana")).isFalse();
        verify(pending).enqueue(eq("ana"), anyString(), eq(T0), any());

        when(pending.due(eq(T0), anyInt())).thenReturn(List.of(
                new PendingSandboxSessionInvalidationPort.PendingInvalidation("ana", 1, T0, "down")));
        when(pending.claim(eq("ana"), eq(T0), any())).thenReturn(true);
        assertThat(linkedSvc.sendDue(T0.plus(4, ChronoUnit.MINUTES))).isEqualTo(1);
        verify(pending).markDone("ana");
    }

    @Test
    void linkedSandboxEraseDueLocationsSkipsWhenProductionHasLegalHoldOrIsUnreachable() {
        TenantLocationService locations = mock(TenantLocationService.class);
        SubscriptionService subscriptions = mock(SubscriptionService.class);
        TenantDeletionPort deletionPort = mock(TenantDeletionPort.class);
        SandboxLinkPort sandboxLink = mock(SandboxLinkPort.class);
        PlatformLink linkedSandbox = new PlatformLink(SANDBOX, "https://prod.example", "", "s".repeat(32), false);

        TenantLocation held = pendingLoc("1", "ana", "held", T0.minus(8, ChronoUnit.DAYS), T0.minus(1, ChronoUnit.HOURS));
        TenantLocation down = pendingLoc("2", "ana", "down", T0.minus(8, ChronoUnit.DAYS), T0.minus(1, ChronoUnit.HOURS));
        when(locations.findDueForErase(T0)).thenReturn(List.of(held, down));
        when(sandboxLink.fetchProductionLocationStatusForPruning("held", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, false, false, true, T0, true, false));
        when(sandboxLink.fetchProductionLocationStatusForPruning("down", "ana"))
                .thenThrow(new SandboxLinkPort.Unavailable("timeout"));

        LocationLifecycleService lifecycle = new LocationLifecycleService(
                locations, deletionPort, mock(BillingPort.class), subscriptions, mock(TenantBackupRestorePort.class),
                SANDBOX, linkedSandbox, sandboxLink, null, null, null, null, FIXED_CLOCK, "Europe/Madrid", 7, 90);
        assertThat(lifecycle.eraseDueLocations()).isZero();
        verify(deletionPort, never()).deleteTenantCompletely(anyString());
    }

    @Test
    void promotionUndoClearsPromotedBundleHashOnSandbox(@TempDir Path tempDir) throws Exception {
        PromotionPort promotionPort = mock(PromotionPort.class);
        SandboxLinkPort sandboxLink = mock(SandboxLinkPort.class);
        TenantBackupRestorePort backupPort = mock(TenantBackupRestorePort.class);
        TenantLocationService locations = mock(TenantLocationService.class);

        Path imagesDir = tempDir.resolve("images");
        Files.createDirectories(imagesDir);
        Path snapshot = tempDir.resolve("snap.zip");
        Files.writeString(snapshot, "snap-bytes");
        String id = UUID.randomUUID().toString();
        when(locations.isOwnerOf("ana", "bistro")).thenReturn(true);
        when(locations.isClosed("bistro")).thenReturn(false);
        when(promotionPort.claimLease(eq("bistro"), eq(T0), any())).thenReturn(OptionalLong.of(1L));
        when(promotionPort.findLatestAppliedOrUndone("bistro")).thenReturn(Optional.of(
                new PromotionPort.Entry(id, "bistro", "ana", PromotionPort.State.APPLIED,
                        null, null, snapshot.toString(), "snap.zip", null,
                        T0.minus(2, ChronoUnit.HOURS), T0.plus(1, ChronoUnit.HOURS), T0.minus(1, ChronoUnit.HOURS), null)));

        PromotionService promo = new PromotionService(
                promotionPort, sandboxLink, backupPort, locations, PROD, FIXED_CLOCK,
                imagesDir.toString(), tempDir.resolve("promos").toString());
        promo.undo("bistro", "ana");
        verify(sandboxLink).recordPromotionBundleHash("bistro", "ana", "");
    }
}
