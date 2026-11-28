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
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SandboxPruningLiveServiceTest {

    private static final Instant T0 = Instant.parse("2026-01-01T10:00:00Z");
    private static final PlatformLink LINKED_SANDBOX = new PlatformLink(
            new PlatformEnvironment("sandbox"), "https://fastbite.example", "", "0123456789abcdef0123456789abcdef", false);

    @TempDir
    Path tempDir;

    private LiveInMemoryStore store;
    private TenantLocationService locations;
    private TenantDeletionPort deletionPort;
    private AdminExceptionService adminExceptions;
    private AccountMailOutboxPort mailOutbox;
    private SandboxLinkPort sandboxLink;
    private TenantBackupRestorePort backupRestorePort;
    private LocalSandboxArchiveStorage archiveStorage;
    private PlatformAdmins admins;

    @BeforeEach
    void setUp() throws IOException {
        store = new LiveInMemoryStore();
        locations = mock(TenantLocationService.class);
        deletionPort = mock(TenantDeletionPort.class);
        adminExceptions = mock(AdminExceptionService.class);
        mailOutbox = mock(AccountMailOutboxPort.class);
        sandboxLink = mock(SandboxLinkPort.class);
        backupRestorePort = mock(TenantBackupRestorePort.class);
        admins = new PlatformAdmins("brasatech");

        Path imagesDir = tempDir.resolve("images");
        Files.createDirectories(imagesDir);
        archiveStorage = new LocalSandboxArchiveStorage(imagesDir.toString(), "");

        when(deletionPort.isProtectedTenant(anyString())).thenAnswer(inv -> {
            String t = inv.getArgument(0);
            return "default".equals(t) || "kebab".equals(t) || "public".equals(t);
        });
        when(adminExceptions.isPruningExempt(anyString(), anyString())).thenReturn(false);
        when(adminExceptions.isUnderLegalHold(anyString(), anyString())).thenReturn(false);
        when(adminExceptions.effectivePruningDays(anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> OptionalInt.of(inv.getArgument(2)));
        when(mailOutbox.enqueueSandboxPruningNotice(anyString(), anyString(), any(), any())).thenReturn(true);
        doAnswer(inv -> {
            var out = (java.io.OutputStream) inv.getArgument(1);
            out.write("PK\u0003\u0004dummy-zip-content".getBytes(StandardCharsets.UTF_8));
            return null;
        }).when(backupRestorePort).exportBackup(anyString(), any());
    }

    private SandboxPruningService serviceAt(Instant now, boolean liveAllowed) {
        return serviceAt(now, liveAllowed, archiveStorage);
    }

    private SandboxPruningService serviceAt(Instant now, boolean liveAllowed, SandboxArchiveStoragePort storage) {
        return new SandboxPruningService(
                store,
                locations,
                deletionPort,
                adminExceptions,
                mailOutbox,
                new PlatformEnvironment("sandbox"),
                LINKED_SANDBOX,
                sandboxLink,
                admins,
                Clock.fixed(now, ZoneOffset.UTC),
                liveAllowed,
                backupRestorePort,
                storage);
    }

    private static TenantLocation loc(String tenantId, String owner) {
        return new TenantLocation("id-" + tenantId, owner, tenantId, "RESTAURANT", null);
    }

    @Test
    void idleLiveWithMatchingHashDropsKeepsMappingEmailsOnceAndRebuildsOnOpen() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        when(locations.getLocation("bistro")).thenReturn(Optional.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        store.recordPromotedBundleHash("bistro", "abc123hash");

        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));
        when(backupRestorePort.computeProductionBundleHash("bistro")).thenReturn("abc123hash");

        // Day 29: still promoted, not idle yet
        SandboxPruningService.RunSummary d29 = serviceAt(T0.plus(29, ChronoUnit.DAYS), true).runBatch();
        assertThat(d29.dropped()).isZero();
        assertThat(d29.archived()).isZero();
        assertThat(store.states.get("bistro").lastStage()).isEqualTo(SandboxPruningStage.PROMOTED);

        // Day 30: idle with nothing unpromoted -> DROP
        SandboxPruningService.RunSummary d30 = serviceAt(T0.plus(30, ChronoUnit.DAYS), true).runBatch();
        assertThat(d30.dropped()).isEqualTo(1);
        assertThat(d30.archived()).isZero();
        assertThat(d30.emailsQueued()).isEqualTo(1);
        verify(deletionPort, times(1)).dropTenantDataKeepMapping("bistro");
        verify(deletionPort, never()).deleteTenantCompletely("bistro");
        verify(mailOutbox, times(1)).enqueueSandboxPruningNotice(
                eq("bistro"), eq(SandboxPruningService.PURPOSE_LIVE_DROPPED), contains("days=30"), any());
        assertThat(store.states.get("bistro").lastStage()).isEqualTo(SandboxPruningStage.LIVE_IDLE_DROP);
        assertThat(store.states.get("bistro").droppedAt()).isNotNull();

        // Next open: rebuilds from production using existing production-bundle path
        when(sandboxLink.streamProductionSetupBundle(eq("bistro"), eq("ana"), anyLong()))
                .thenReturn(new ByteArrayInputStream("PK\u0003\u0004prod-setup".getBytes(StandardCharsets.UTF_8)));
        when(backupRestorePort.computeProductionBundleHash("bistro")).thenReturn("newprodhash");

        SandboxPruningService.WakeResult wake = serviceAt(T0.plus(35, ChronoUnit.DAYS), true).ensureAwake("bistro", "ana");
        assertThat(wake).isEqualTo(SandboxPruningService.WakeResult.REBUILT_FROM_PRODUCTION);
        verify(deletionPort).provisionTenantSchema("bistro");
        verify(backupRestorePort).importProductionBundle(eq("bistro"), any());
        assertThat(store.states.get("bistro").droppedAt()).isNull();
        assertThat(store.states.get("bistro").lastPromotedBundleHash()).isEqualTo("newprodhash");
        assertThat(store.states.get("bistro").restoredBannerPending()).isFalse();
    }

    @Test
    void idleLiveWithUnpromotedChangesOrUnknownHashArchivesVerifiesRestoresWithOneTimeBannerAndKeepsZipFor7Days() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("changed", "ana"), loc("unknown", "luis")));
        store.register("changed", T0);
        store.recordPromotedBundleHash("changed", "oldhash");
        store.register("unknown", T0); // null hash -> unknown counts as changed -> ARCHIVE

        when(sandboxLink.fetchProductionLocationStatusForPruning(anyString(), anyString()))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));
        when(backupRestorePort.computeProductionBundleHash("changed")).thenReturn("newhash");

        Instant d30 = T0.plus(30, ChronoUnit.DAYS);
        SandboxPruningService.RunSummary summary = serviceAt(d30, true).runBatch();
        assertThat(summary.archived()).isEqualTo(2);
        assertThat(summary.dropped()).isZero();
        assertThat(summary.emailsQueued()).isEqualTo(2);

        SandboxPruningState changedState = store.states.get("changed");
        String originalZip = changedState.archivePath();
        assertThat(changedState.lastStage()).isEqualTo(SandboxPruningStage.ARCHIVED);
        assertThat(originalZip).isNotBlank();
        assertThat(changedState.archiveSizeBytes()).isGreaterThan(0L);
        assertThat(changedState.archiveSha256()).hasSize(64);
        Instant expectedExpiry = ZonedDateTime.ofInstant(d30, ZoneOffset.UTC).plusMonths(12).toInstant();
        assertThat(changedState.archiveExpiresAt()).isEqualTo(expectedExpiry);
        assertThat(archiveStorage.verifyArchive(originalZip, changedState.archiveSizeBytes(), changedState.archiveSha256())).isTrue();
        verify(mailOutbox).enqueueSandboxPruningNotice(
                eq("changed"), eq(SandboxPruningService.PURPOSE_LIVE_ARCHIVED), contains("months=12"), eq(d30));

        // Open archived sandbox -> restored with one-time banner; zip is KEPT for 7 days!
        Instant wakeTime = d30.plus(5, ChronoUnit.DAYS);
        SandboxPruningService svc = serviceAt(wakeTime, true);
        SandboxPruningService.WakeResult wake = svc.ensureAwake("changed", "ana");
        assertThat(wake).isEqualTo(SandboxPruningService.WakeResult.RESTORED_FROM_ARCHIVE);
        verify(deletionPort).provisionTenantSchema("changed");
        verify(backupRestorePort).importRestore(eq("changed"), any());
        assertThat(svc.consumeRestoredBanner("changed")).isTrue();
        assertThat(svc.consumeRestoredBanner("changed")).isFalse();
        assertThat(store.states.get("changed").isArchived()).isFalse();
        assertThat(store.states.get("changed").restoredArchivePath()).isEqualTo(originalZip);
        assertThat(archiveStorage.verifyArchive(originalZip, null, null)).isTrue();

        // Day +6 after wake: zip still retained
        serviceAt(wakeTime.plus(6, ChronoUnit.DAYS), true).runBatch();
        assertThat(archiveStorage.verifyArchive(originalZip, null, null)).isTrue();

        // Day +7 after wake: pruning job deletes the restored zip
        SandboxPruningService.RunSummary cleanup = serviceAt(wakeTime.plus(7, ChronoUnit.DAYS), true).runBatch();
        assertThat(cleanup.archivesExpired()).isGreaterThanOrEqualTo(1);
        assertThat(archiveStorage.verifyArchive(originalZip, null, null)).isFalse();
        assertThat(store.states.get("changed").restoredArchivePath()).isNull();
    }

    @Test
    void lostClaimPreventsDropAndDeletesNewArchiveZip() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        // Simulate claim loss while archiving (e.g., another instance took over after lease expired)
        doAnswer(inv -> {
            var out = (java.io.OutputStream) inv.getArgument(1);
            out.write("PK\u0003\u0004zip-while-claim-lost".getBytes(StandardCharsets.UTF_8));
            store.claimTokens.put("bistro", "other-instance-token");
            return null;
        }).when(backupRestorePort).exportBackup(eq("bistro"), any());

        SandboxPruningService.RunSummary summary = serviceAt(T0.plus(35, ChronoUnit.DAYS), true).runBatch();
        assertThat(summary.archived()).isZero();
        assertThat(summary.dropped()).isZero();
        verify(deletionPort, never()).dropTenantDataKeepMapping("bistro");
        verify(mailOutbox, never()).enqueueSandboxPruningNotice(anyString(), anyString(), any(), any());
        // New zip must have been deleted so no orphan zip remains!
        assertThat(countZipFiles(archiveStorage.getArchivesRoot())).isZero();
    }

    @Test
    void concurrentLoginDuringArchivePreventsDropAndDeletesNewArchiveZip() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        Instant d35 = T0.plus(35, ChronoUnit.DAYS);
        // Simulate a login arriving on another instance while the zip is being exported!
        doAnswer(inv -> {
            var out = (java.io.OutputStream) inv.getArgument(1);
            out.write("PK\u0003\u0004zip-during-login".getBytes(StandardCharsets.UTF_8));
            store.recordLogin("bistro", d35.plusSeconds(1));
            return null;
        }).when(backupRestorePort).exportBackup(eq("bistro"), any());

        SandboxPruningService.RunSummary summary = serviceAt(d35, true).runBatch();
        assertThat(summary.archived()).isZero();
        assertThat(summary.dropped()).isZero();
        verify(deletionPort, never()).dropTenantDataKeepMapping("bistro");
        verify(mailOutbox, never()).enqueueSandboxPruningNotice(anyString(), anyString(), any(), any());
        assertThat(countZipFiles(archiveStorage.getArchivesRoot())).isZero();
    }

    @Test
    void twoConcurrentWakesPerformSingleRestoreAndKeepZip() throws Exception {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        Instant d30 = T0.plus(30, ChronoUnit.DAYS);
        assertThat(serviceAt(d30, true).runBatch().archived()).isEqualTo(1);
        String zipPath = store.states.get("bistro").archivePath();

        CountDownLatch insideImport = new CountDownLatch(1);
        CountDownLatch releaseImport = new CountDownLatch(1);
        doAnswer(inv -> {
            insideImport.countDown();
            releaseImport.await(5, TimeUnit.SECONDS);
            return TenantBackupRestorePort.RestoreResult.UNLOCKED;
        }).when(backupRestorePort).importRestore(eq("bistro"), any());

        // Two separate service instances (simulating two JVMs sharing the DB store)
        SandboxPruningService instanceA = serviceAt(d30.plus(1, ChronoUnit.DAYS), true);
        SandboxPruningService instanceB = serviceAt(d30.plus(1, ChronoUnit.DAYS), true);

        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<SandboxPruningService.WakeResult> fA = pool.submit(() -> instanceA.ensureAwake("bistro", "ana"));
            assertThat(insideImport.await(5, TimeUnit.SECONDS)).isTrue();
            SandboxPruningService.WakeResult rB = instanceB.ensureAwake("bistro", "ana");
            assertThat(rB).isEqualTo(SandboxPruningService.WakeResult.IN_PROGRESS);
            releaseImport.countDown();
            assertThat(fA.get(5, TimeUnit.SECONDS)).isEqualTo(SandboxPruningService.WakeResult.RESTORED_FROM_ARCHIVE);
        }

        verify(backupRestorePort, times(1)).importRestore(eq("bistro"), any());
        // Zip is kept for 7 days after wake!
        assertThat(archiveStorage.verifyArchive(zipPath, null, null)).isTrue();
    }

    @Test
    void wakeBetweenCommitAndDropIsBlockedUntilDropFinishes() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        Instant d30 = T0.plus(30, ChronoUnit.DAYS);
        SandboxPruningService wakingInstance = serviceAt(d30, true);
        List<SandboxPruningService.WakeResult> concurrentResults = new ArrayList<>();
        doAnswer(inv -> {
            // While drop is in flight AFTER commit, another instance tries to wake -> MUST be blocked (IN_PROGRESS)!
            concurrentResults.add(wakingInstance.ensureAwake("bistro", "ana"));
            return null;
        }).when(deletionPort).dropTenantDataKeepMapping("bistro");

        assertThat(serviceAt(d30, true).runBatch().archived()).isEqualTo(1);
        assertThat(concurrentResults).containsExactly(SandboxPruningService.WakeResult.IN_PROGRESS);
        verify(backupRestorePort, never()).importRestore(eq("bistro"), any());
        // After drop finishes and claim is released, wake succeeds!
        assertThat(wakingInstance.ensureAwake("bistro", "ana")).isEqualTo(SandboxPruningService.WakeResult.RESTORED_FROM_ARCHIVE);
    }

    @Test
    void expiryDuringActiveWakeKeepsZipIntact() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        Instant d30 = T0.plus(30, ChronoUnit.DAYS);
        assertThat(serviceAt(d30, true).runBatch().archived()).isEqualTo(1);
        String archivePath = store.states.get("bistro").archivePath();
        Instant expiresAt = store.states.get("bistro").archiveExpiresAt();

        // Simulate an active wake holding the wake lock at expiry time
        Instant tExp = expiresAt.plus(1, ChronoUnit.DAYS);
        assertThat(store.claimWake("bistro", "active-wake", tExp, tExp.plus(15, ChronoUnit.MINUTES))).isTrue();

        SandboxPruningService.RunSummary summary = serviceAt(tExp, true).runBatch();
        assertThat(summary.archivesExpired()).isZero();
        assertThat(archiveStorage.verifyArchive(archivePath, null, null)).isTrue();
    }

    @Test
    void wakeAbortsBeforeImportIfWakeTokenLost() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        Instant d30 = T0.plus(30, ChronoUnit.DAYS);
        assertThat(serviceAt(d30, true).runBatch().archived()).isEqualTo(1);

        // Simulate wake token being lost/overwritten while provisioning schema (before importRestore)
        doAnswer(inv -> {
            SandboxPruningState prev = store.states.get("bistro");
            store.states.put("bistro", new SandboxPruningState("bistro", prev.lastLoginAt(), prev.idleWarnedAt(),
                    prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                    prev.lastHiddenAt(), prev.lastUndoneAt(), prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                    prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt(),
                    prev.lastPromotedBundleHash(), prev.archivedAt(), prev.archiveExpiresAt(), prev.archivePath(),
                    prev.archiveSizeBytes(), prev.archiveSha256(), prev.droppedAt(), prev.restoredBannerPending(),
                    prev.liveNotifiedAt(), "stolen-wake-token", d30.plus(2, ChronoUnit.DAYS),
                    prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            return null;
        }).when(deletionPort).provisionTenantSchema("bistro");

        SandboxPruningService.WakeResult result = serviceAt(d30.plus(1, ChronoUnit.DAYS), true).ensureAwake("bistro", "ana");
        assertThat(result).isEqualTo(SandboxPruningService.WakeResult.IN_PROGRESS);
        verify(backupRestorePort, never()).importRestore(eq("bistro"), any());
    }

    @Test
    void secondRestoreDeletesOlderRestoredArchiveZip() throws Exception {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        // First archive + restore -> zip1 stored in restored_archive_path
        Instant d30 = T0.plus(30, ChronoUnit.DAYS);
        assertThat(serviceAt(d30, true).runBatch().archived()).isEqualTo(1);
        String zip1 = store.states.get("bistro").archivePath();
        assertThat(serviceAt(d30.plus(1, ChronoUnit.DAYS), true).ensureAwake("bistro", "ana"))
                .isEqualTo(SandboxPruningService.WakeResult.RESTORED_FROM_ARCHIVE);
        assertThat(archiveStorage.verifyArchive(zip1, null, null)).isTrue();

        // Second archive + restore (before 7-day cleanup) -> zip1 must be deleted when zip2 replaces it!
        Instant d70 = d30.plus(40, ChronoUnit.DAYS);
        // Simulate zip1 still present (not yet cleaned) on second archive/restore cycle
        store.states.computeIfPresent("bistro", (k, prev) -> new SandboxPruningState(
                prev.tenantId(), prev.lastLoginAt(), prev.idleWarnedAt(),
                prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                prev.lastHiddenAt(), prev.lastUndoneAt(), prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt(),
                prev.lastPromotedBundleHash(), prev.archivedAt(), prev.archiveExpiresAt(), prev.archivePath(),
                prev.archiveSizeBytes(), prev.archiveSha256(), prev.droppedAt(), prev.restoredBannerPending(),
                prev.liveNotifiedAt(), prev.wakeToken(), prev.wakeExpiresAt(), zip1, d70.plus(5, ChronoUnit.DAYS)));

        assertThat(serviceAt(d70, true).runBatch().archived()).isEqualTo(1);
        String zip2 = store.states.get("bistro").archivePath();
        assertThat(zip2).isNotEqualTo(zip1);
        assertThat(serviceAt(d70.plus(1, ChronoUnit.DAYS), true).ensureAwake("bistro", "ana"))
                .isEqualTo(SandboxPruningService.WakeResult.RESTORED_FROM_ARCHIVE);
        assertThat(archiveStorage.verifyArchive(zip1, null, null)).isFalse();
        assertThat(archiveStorage.verifyArchive(zip2, null, null)).isTrue();
    }

    @Test
    void legalHoldPreventsArchiveExpiry() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        Instant d30 = T0.plus(30, ChronoUnit.DAYS);
        assertThat(serviceAt(d30, true).runBatch().archived()).isEqualTo(1);
        String archivePath = store.states.get("bistro").archivePath();
        Instant expiresAt = store.states.get("bistro").archiveExpiresAt();

        // Place LEGAL_HOLD before expiry date passes
        when(adminExceptions.isUnderLegalHold("bistro", "ana")).thenReturn(true);
        SandboxPruningService.RunSummary after = serviceAt(expiresAt.plus(30, ChronoUnit.DAYS), true).runBatch();
        assertThat(after.archivesExpired()).isZero();
        assertThat(after.skippedExempt()).isEqualTo(1);
        assertThat(archiveStorage.verifyArchive(archivePath, null, null)).isTrue();
    }

    @Test
    void insufficientDeadlineBudgetSkipsArchiveForNextRun() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bigshop", "ana")));
        store.register("bigshop", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bigshop", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        Instant now = T0.plus(35, ChronoUnit.DAYS);
        // Only 15s remaining (< 30s ARCHIVE_TENANT_BUDGET)
        SandboxPruningService.RunSummary summary = serviceAt(now, true).runBatch(20, now.plusSeconds(15));
        assertThat(summary.archived()).isZero();
        verify(deletionPort, never()).dropTenantDataKeepMapping("bigshop");
        assertThat(store.states.get("bigshop").lastEvaluatedAt()).isNull();
        assertThat(store.claimTokens).isEmpty();
    }

    @Test
    void deleteStateRemovesStoredAndRestoredArchives() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        Instant d30 = T0.plus(30, ChronoUnit.DAYS);
        assertThat(serviceAt(d30, true).runBatch().archived()).isEqualTo(1);
        String archivePath = store.states.get("bistro").archivePath();
        assertThat(archiveStorage.verifyArchive(archivePath, null, null)).isTrue();

        serviceAt(d30.plus(1, ChronoUnit.DAYS), true).deleteState("bistro");
        assertThat(store.states).doesNotContainKey("bistro");
        assertThat(archiveStorage.verifyArchive(archivePath, null, null)).isFalse();
    }

    @Test
    void restoreFailureKeepsArchiveIntact() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        Instant d30 = T0.plus(30, ChronoUnit.DAYS);
        assertThat(serviceAt(d30, true).runBatch().archived()).isEqualTo(1);
        String archivePath = store.states.get("bistro").archivePath();
        Long archiveSize = store.states.get("bistro").archiveSizeBytes();
        String archiveSha = store.states.get("bistro").archiveSha256();

        doThrow(new IllegalStateException("DB restore exploded")).when(backupRestorePort).importRestore(eq("bistro"), any());
        SandboxPruningService.WakeResult wake = serviceAt(d30.plus(1, ChronoUnit.DAYS), true).ensureAwake("bistro", "ana");
        assertThat(wake).isEqualTo(SandboxPruningService.WakeResult.FAILED);

        assertThat(store.states.get("bistro").isArchived()).isTrue();
        assertThat(store.states.get("bistro").archivePath()).isEqualTo(archivePath);
        assertThat(archiveStorage.verifyArchive(archivePath, archiveSize, archiveSha)).isTrue();
    }

    @Test
    void archiveReadBackFailureDoesNotDropLiveCopy() throws Exception {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        SandboxArchiveStoragePort failingStorage = mock(SandboxArchiveStoragePort.class);
        when(failingStorage.writeAndVerify(eq("bistro"), any())).thenThrow(new IOException("read-back checksum mismatch"));

        SandboxPruningService.RunSummary summary = serviceAt(T0.plus(35, ChronoUnit.DAYS), true, failingStorage).runBatch();
        assertThat(summary.archived()).isZero();
        assertThat(summary.dropped()).isZero();
        verify(deletionPort, never()).dropTenantDataKeepMapping("bistro");
        verify(mailOutbox, never()).enqueueSandboxPruningNotice(anyString(), anyString(), any(), any());
    }

    @Test
    void archiveExpiryDeletesArchiveAfterRetentionMonths() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        Instant d30 = T0.plus(30, ChronoUnit.DAYS);
        assertThat(serviceAt(d30, true).runBatch().archived()).isEqualTo(1);
        String archivePath = store.states.get("bistro").archivePath();
        Instant expiresAt = store.states.get("bistro").archiveExpiresAt();
        assertThat(archiveStorage.verifyArchive(archivePath, null, null)).isTrue();

        SandboxPruningService.RunSummary before = serviceAt(expiresAt.minus(1, ChronoUnit.DAYS), true).runBatch();
        assertThat(before.archivesExpired()).isZero();
        assertThat(archiveStorage.verifyArchive(archivePath, null, null)).isTrue();

        SandboxPruningService.RunSummary after = serviceAt(expiresAt.plus(1, ChronoUnit.DAYS), true).runBatch();
        assertThat(after.archivesExpired()).isEqualTo(1);
        assertThat(archiveStorage.verifyArchive(archivePath, null, null)).isFalse();
        assertThat(store.states.get("bistro").isArchived()).isFalse();
        assertThat(store.states.get("bistro").lastStage()).isEqualTo(SandboxPruningStage.LIVE_IDLE_DROP);
    }

    @Test
    void dryRunAndLiveLockNeverDropArchiveOrEmail() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("clean", "ana"), loc("dirty", "luis")));
        store.register("clean", T0);
        store.recordPromotedBundleHash("clean", "samehash");
        store.register("dirty", T0);
        when(backupRestorePort.computeProductionBundleHash("clean")).thenReturn("samehash");
        when(sandboxLink.fetchProductionLocationStatusForPruning(anyString(), anyString()))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        SandboxPruningService.RunSummary summary = serviceAt(T0.plus(35, ChronoUnit.DAYS), false).runBatch();
        assertThat(summary.dryRun()).isTrue();
        assertThat(summary.dropped()).isZero();
        assertThat(summary.archived()).isZero();
        assertThat(summary.emailsQueued()).isZero();
        verify(deletionPort, never()).dropTenantDataKeepMapping(anyString());
        assertThat(store.states.get("clean").lastStage()).isEqualTo(SandboxPruningStage.LIVE_IDLE_DROP);
        assertThat(store.states.get("clean").dryRunWouldAction()).isEqualTo(SandboxPruningAction.DROP_LIVE_IDLE);
        assertThat(store.states.get("dirty").lastStage()).isEqualTo(SandboxPruningStage.LIVE_IDLE_ARCHIVE);
        assertThat(store.states.get("dirty").dryRunWouldAction()).isEqualTo(SandboxPruningAction.ARCHIVE_LIVE_IDLE);
    }

    @Test
    void productionUnreachableOr404OrOwnerMismatchAndExemptionsSkipLivePruning() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(
                loc("a_exempt", "ana"), loc("b_owner_mismatch_404", "luis"), loc("c_unreachable", "marta")));
        store.register("a_exempt", T0);
        store.register("b_owner_mismatch_404", T0);
        store.register("c_unreachable", T0);

        when(sandboxLink.fetchProductionLocationStatusForPruning("a_exempt", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));
        when(adminExceptions.isPruningExempt("a_exempt", "ana")).thenReturn(true);
        when(sandboxLink.fetchProductionLocationStatusForPruning("b_owner_mismatch_404", "luis"))
                .thenThrow(new SandboxLinkPort.Unavailable("Production answered 404"));
        when(sandboxLink.fetchProductionLocationStatusForPruning("c_unreachable", "marta"))
                .thenThrow(new SandboxLinkPort.Unavailable("timeout"));

        SandboxPruningService.RunSummary summary = serviceAt(T0.plus(60, ChronoUnit.DAYS), true).runBatch();
        assertThat(summary.skippedExempt()).isEqualTo(1);
        assertThat(summary.skippedUnreachable()).isEqualTo(2);
        assertThat(summary.dropped()).isZero();
        assertThat(summary.archived()).isZero();
        verify(deletionPort, never()).dropTenantDataKeepMapping(anyString());
    }

    @Test
    void settingsValidateAndAuditLiveIdleDaysAndArchiveRetentionMonths() {
        SandboxPruningService svc = serviceAt(T0, true);
        SandboxPruningSettings saved = svc.updateSettings(true, false, 26, 33, 45, 55, 60, 7, 7, 45, 18, "brasatech");
        assertThat(saved.liveIdleDays()).isEqualTo(45);
        assertThat(saved.archiveRetentionMonths()).isEqualTo(18);
        assertThat(store.audits).hasSize(1);
        assertThat(store.audits.getFirst().changesSummary())
                .contains("liveIdleDays: 30 -> 45")
                .contains("archiveRetentionMonths: 12 -> 18");

        assertThatThrownBy(() -> svc.updateSettings(true, false, 26, 33, 45, 55, 60, 7, 7, 0, 12, "brasatech"))
                .isInstanceOf(LocalizedRejection.class);
        assertThatThrownBy(() -> svc.updateSettings(true, false, 26, 33, 45, 55, 60, 7, 7, 30, 0, "brasatech"))
                .isInstanceOf(LocalizedRejection.class);
    }

    @Test
    void localArchiveStorageRejectsPublicUploadDirectoryAndDetectsTampering() throws Exception {
        Path imagesDir = tempDir.resolve("pubimages");
        Files.createDirectories(imagesDir);
        assertThatThrownBy(() -> new LocalSandboxArchiveStorage(imagesDir.toString(), imagesDir.resolve("nested").toString()))
                .isInstanceOf(IllegalStateException.class);

        SandboxArchiveStoragePort.StoredArchive stored = archiveStorage.writeAndVerify(
                "bistro", out -> out.write("hello-archive".getBytes(StandardCharsets.UTF_8)));
        assertThat(archiveStorage.verifyArchive(stored.relativePath(), stored.sizeBytes(), stored.sha256())).isTrue();

        Path physical = archiveStorage.getArchivesRoot().resolve(stored.relativePath());
        Files.writeString(physical, "tampered-data");
        assertThat(archiveStorage.verifyArchive(stored.relativePath(), stored.sizeBytes(), stored.sha256())).isFalse();
        assertThat(archiveStorage.verifyArchive("../escape.zip", null, null)).isFalse();
    }

    @Test
    void restoredArchiveCleanupToleratesAlreadyMissingFile() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        Instant deleteAfter = T0.plus(7, ChronoUnit.DAYS);
        store.states.put("bistro", new SandboxPruningState(
                "bistro", T0.plus(5, ChronoUnit.DAYS), null, null, null, null, null, null,
                SandboxPruningStage.PROMOTED, SandboxPruningAction.NONE, null, null, null, T0,
                null, null, null, null, null, null, null, false, null, null, null,
                "bistro/already-gone.zip", deleteAfter));

        SandboxArchiveStoragePort missingStorage = mock(SandboxArchiveStoragePort.class);
        try {
            when(missingStorage.deleteArchive("bistro/already-gone.zip"))
                    .thenThrow(new NoSuchFileException("bistro/already-gone.zip"));
        } catch (IOException ignored) {
        }

        SandboxPruningService svc = serviceAt(deleteAfter.plusSeconds(60), true, missingStorage);
        SandboxPruningService.RunSummary summary = svc.runBatch();
        assertThat(summary.archivesExpired()).isEqualTo(1);
        assertThat(store.findState("bistro").orElseThrow().restoredArchivePath()).isNull();
    }

    @Test
    void wakeDoesNotResetLastLoginAtUntilSuccessfulLogin() {
        store.settings = new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 30, 12, "brasatech", T0);
        when(locations.getAllLocations()).thenReturn(List.of(loc("bistro", "ana")));
        store.register("bistro", T0);
        store.recordLogin("bistro", T0.plus(1, ChronoUnit.DAYS));
        when(sandboxLink.fetchProductionLocationStatusForPruning("bistro", "ana"))
                .thenReturn(new SandboxLinkPort.ProductionLocationStatus(true, false, true, false));

        Instant d32 = T0.plus(32, ChronoUnit.DAYS);
        assertThat(serviceAt(d32, true).runBatch().archived()).isEqualTo(1);
        Instant beforeWake = store.findState("bistro").orElseThrow().lastLoginAt();
        assertThat(beforeWake).isEqualTo(T0.plus(1, ChronoUnit.DAYS));

        Instant wakeTime = d32.plus(2, ChronoUnit.DAYS);
        SandboxPruningService wakeSvc = serviceAt(wakeTime, true);
        assertThat(wakeSvc.ensureAwake("bistro", null)).isEqualTo(SandboxPruningService.WakeResult.RESTORED_FROM_ARCHIVE);
        // J58: waking (e.g. from a failed login attempt) MUST NOT reset last_login_at!
        assertThat(store.findState("bistro").orElseThrow().lastLoginAt()).isEqualTo(beforeWake);

        // Only a successful login resets idle time.
        wakeSvc.recordTenantLogin("bistro");
        assertThat(store.findState("bistro").orElseThrow().lastLoginAt()).isEqualTo(wakeTime);
    }

    private static long countZipFiles(Path root) {
        if (!Files.exists(root)) {
            return 0;
        }
        try (var stream = Files.walk(root)) {
            return stream.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".zip")).count();
        } catch (IOException e) {
            return -1;
        }
    }

    private static class LiveInMemoryStore implements SandboxPruningStore {
        SandboxPruningSettings settings = SandboxPruningSettings.DEFAULTS;
        final List<SandboxPruningSettingsAudit> audits = new ArrayList<>();
        final Map<String, SandboxPruningState> states = new HashMap<>();
        final Map<String, Instant> createdAt = new HashMap<>();
        final Map<String, String> claimTokens = new HashMap<>();
        final Map<String, Instant> claimExpires = new HashMap<>();

        synchronized void register(String tenantId, Instant created) {
            createdAt.put(tenantId, created);
            states.putIfAbsent(tenantId, new SandboxPruningState(
                    tenantId, null, null, null, null, null, null, null,
                    null, null, null, null, null, null));
        }

        @Override
        public synchronized SandboxPruningSettings loadSettings() {
            return settings;
        }

        @Override
        public synchronized SandboxPruningSettings saveSettings(SandboxPruningSettings s, String changedBy, Instant changedAt, String summary) {
            settings = s;
            if (summary != null && !summary.isBlank()) {
                audits.add(0, new SandboxPruningSettingsAudit(UUID.randomUUID(), changedBy, changedAt, summary));
            }
            return settings;
        }

        @Override
        public synchronized List<SandboxPruningSettingsAudit> listAudit(int limit) {
            return audits.stream().limit(limit).toList();
        }

        @Override
        public synchronized Optional<SandboxPruningState> findState(String tenantId) {
            return Optional.ofNullable(states.get(tenantId));
        }

        @Override
        public synchronized Map<String, SandboxPruningState> findAllStates() {
            return Map.copyOf(states);
        }

        @Override
        public synchronized Map<String, Instant> findAllLocationCreatedAt() {
            return Map.copyOf(createdAt);
        }

        @Override
        public synchronized void recordLogin(String tenantId, Instant loginAt) {
            SandboxPruningState prev = states.get(tenantId);
            if (prev == null) {
                states.put(tenantId, new SandboxPruningState(tenantId, loginAt, null, null, null, null, null, null, null, null, null, null, null, null));
            } else {
                states.put(tenantId, new SandboxPruningState(tenantId, loginAt, null,
                        prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                        prev.lastHiddenAt(), prev.lastUndoneAt(), prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                        prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt(),
                        prev.lastPromotedBundleHash(), prev.archivedAt(), prev.archiveExpiresAt(), prev.archivePath(),
                        prev.archiveSizeBytes(), prev.archiveSha256(), prev.droppedAt(), prev.restoredBannerPending(),
                        prev.liveNotifiedAt(), prev.wakeToken(), prev.wakeExpiresAt(),
                        prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            }
        }

        @Override
        public void recordUndo(String tenantId, Instant undoneAt) {
        }

        @Override
        public synchronized void deleteState(String tenantId) {
            states.remove(tenantId);
            claimTokens.remove(tenantId);
            claimExpires.remove(tenantId);
        }

        @Override
        public synchronized void recordPromotedBundleHash(String tenantId, String bundleHash) {
            SandboxPruningState prev = states.get(tenantId);
            if (prev != null) {
                states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                        prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                        prev.lastHiddenAt(), prev.lastUndoneAt(), prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                        prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt(),
                        bundleHash, prev.archivedAt(), prev.archiveExpiresAt(), prev.archivePath(),
                        prev.archiveSizeBytes(), prev.archiveSha256(), prev.droppedAt(), prev.restoredBannerPending(),
                        prev.liveNotifiedAt(), prev.wakeToken(), prev.wakeExpiresAt(),
                        prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            }
        }

        @Override
        public synchronized boolean markLiveDropped(
                String tenantId, Instant expectedLastLoginAt, Instant droppedAt, Instant liveNotifiedAt,
                Instant evaluatedAt, String claimToken) {
            SandboxPruningState prev = states.get(tenantId);
            Instant claimExp = claimExpires.get(tenantId);
            if (prev == null || !claimToken.equals(claimTokens.get(tenantId))
                    || claimExp == null || !claimExp.isAfter(evaluatedAt)
                    || !Objects.equals(prev.lastLoginAt(), expectedLastLoginAt)) {
                return false;
            }
            states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                    prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                    prev.lastHiddenAt(), prev.lastUndoneAt(), SandboxPruningStage.LIVE_IDLE_DROP, SandboxPruningAction.NONE, null,
                    null, null, evaluatedAt, prev.lastPromotedBundleHash(), null, null, null, null, null,
                    droppedAt, false, liveNotifiedAt != null ? liveNotifiedAt : prev.liveNotifiedAt(),
                    prev.wakeToken(), prev.wakeExpiresAt(), prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            return true;
        }

        @Override
        public synchronized boolean markLiveArchived(
                String tenantId, Instant expectedLastLoginAt, Instant archivedAt, Instant archiveExpiresAt,
                String archivePath, long archiveSizeBytes, String archiveSha256, Instant droppedAt,
                Instant liveNotifiedAt, Instant evaluatedAt, String claimToken) {
            SandboxPruningState prev = states.get(tenantId);
            Instant claimExp = claimExpires.get(tenantId);
            if (prev == null || !claimToken.equals(claimTokens.get(tenantId))
                    || claimExp == null || !claimExp.isAfter(evaluatedAt)
                    || !Objects.equals(prev.lastLoginAt(), expectedLastLoginAt)) {
                return false;
            }
            states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                    prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                    prev.lastHiddenAt(), prev.lastUndoneAt(), SandboxPruningStage.ARCHIVED, SandboxPruningAction.EXPIRE_ARCHIVE, archiveExpiresAt,
                    null, null, evaluatedAt, prev.lastPromotedBundleHash(), archivedAt, archiveExpiresAt, archivePath,
                    archiveSizeBytes, archiveSha256, droppedAt, false, liveNotifiedAt != null ? liveNotifiedAt : prev.liveNotifiedAt(),
                    prev.wakeToken(), prev.wakeExpiresAt(), prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            return true;
        }

        @Override
        public synchronized boolean markArchiveExpired(String tenantId, Instant droppedAt, Instant evaluatedAt, String claimToken) {
            SandboxPruningState prev = states.get(tenantId);
            Instant claimExp = claimExpires.get(tenantId);
            if (prev == null || !claimToken.equals(claimTokens.get(tenantId))
                    || claimExp == null || !claimExp.isAfter(evaluatedAt)) {
                return false;
            }
            if (prev.wakeExpiresAt() != null && prev.wakeExpiresAt().isAfter(evaluatedAt)) {
                return false;
            }
            states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                    prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                    prev.lastHiddenAt(), prev.lastUndoneAt(), SandboxPruningStage.LIVE_IDLE_DROP, SandboxPruningAction.NONE, null,
                    null, null, evaluatedAt, prev.lastPromotedBundleHash(), null, null, null, null, null,
                    droppedAt, false, prev.liveNotifiedAt(), prev.wakeToken(), prev.wakeExpiresAt(),
                    prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            return true;
        }

        @Override
        public synchronized boolean claimWake(String tenantId, String wakeToken, Instant now, Instant expiresAt) {
            SandboxPruningState prev = states.get(tenantId);
            if (prev == null || !prev.isSleeping()) {
                return false;
            }
            Instant claimExp = claimExpires.get(tenantId);
            if (claimTokens.get(tenantId) != null && (claimExp == null || claimExp.isAfter(now))) {
                return false;
            }
            if (prev.wakeExpiresAt() != null && prev.wakeExpiresAt().isAfter(now)) {
                return false;
            }
            states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                    prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                    prev.lastHiddenAt(), prev.lastUndoneAt(), prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                    prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt(),
                    prev.lastPromotedBundleHash(), prev.archivedAt(), prev.archiveExpiresAt(), prev.archivePath(),
                    prev.archiveSizeBytes(), prev.archiveSha256(), prev.droppedAt(), prev.restoredBannerPending(),
                    prev.liveNotifiedAt(), wakeToken, expiresAt,
                    prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            return true;
        }

        @Override
        public synchronized boolean renewWake(String tenantId, String wakeToken, Instant newExpiresAt) {
            SandboxPruningState prev = states.get(tenantId);
            if (prev == null || !wakeToken.equals(prev.wakeToken())) {
                return false;
            }
            states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                    prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                    prev.lastHiddenAt(), prev.lastUndoneAt(), prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                    prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt(),
                    prev.lastPromotedBundleHash(), prev.archivedAt(), prev.archiveExpiresAt(), prev.archivePath(),
                    prev.archiveSizeBytes(), prev.archiveSha256(), prev.droppedAt(), prev.restoredBannerPending(),
                    prev.liveNotifiedAt(), wakeToken, newExpiresAt,
                    prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            return true;
        }

        @Override
        public synchronized void releaseWake(String tenantId, String wakeToken) {
            SandboxPruningState prev = states.get(tenantId);
            if (prev != null && wakeToken.equals(prev.wakeToken())) {
                states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                        prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                        prev.lastHiddenAt(), prev.lastUndoneAt(), prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                        prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt(),
                        prev.lastPromotedBundleHash(), prev.archivedAt(), prev.archiveExpiresAt(), prev.archivePath(),
                        prev.archiveSizeBytes(), prev.archiveSha256(), prev.droppedAt(), prev.restoredBannerPending(),
                        prev.liveNotifiedAt(), null, null,
                        prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            }
        }

        @Override
        public synchronized boolean markAwakeFromRebuild(String tenantId, String wakeToken, String promotedBundleHash, Instant now) {
            SandboxPruningState prev = states.get(tenantId);
            if (prev == null || !wakeToken.equals(prev.wakeToken())) {
                return false;
            }
            states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                    prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                    prev.lastHiddenAt(), prev.lastUndoneAt(), SandboxPruningStage.PROMOTED, SandboxPruningAction.NONE, null,
                    null, null, prev.lastEvaluatedAt(), promotedBundleHash, null, null, null, null, null,
                    null, false, null, null, null, prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            return true;
        }

        @Override
        public synchronized boolean markAwakeFromArchive(
                String tenantId, String wakeToken, String restoredArchivePath, Instant deleteAfter, Instant now) {
            SandboxPruningState prev = states.get(tenantId);
            if (prev == null || !wakeToken.equals(prev.wakeToken())) {
                return false;
            }
            states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                    prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                    prev.lastHiddenAt(), prev.lastUndoneAt(), SandboxPruningStage.PROMOTED, SandboxPruningAction.NONE, null,
                    null, null, prev.lastEvaluatedAt(), prev.lastPromotedBundleHash(), null, null, null, null, null,
                    null, true, null, null, null, restoredArchivePath, deleteAfter));
            return true;
        }

        @Override
        public synchronized List<RestoredArchiveCleanup> findExpiredRestoredArchives(Instant now, int limit) {
            return states.values().stream()
                    .filter(s -> s.restoredArchivePath() != null && s.restoredArchiveDeleteAfter() != null
                            && !s.restoredArchiveDeleteAfter().isAfter(now))
                    .limit(limit)
                    .map(s -> new RestoredArchiveCleanup(s.tenantId(), s.restoredArchivePath()))
                    .toList();
        }

        @Override
        public synchronized void clearRestoredArchive(String tenantId, String expectedArchivePath) {
            SandboxPruningState prev = states.get(tenantId);
            if (prev != null && expectedArchivePath.equals(prev.restoredArchivePath())) {
                states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                        prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                        prev.lastHiddenAt(), prev.lastUndoneAt(), prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                        prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt(),
                        prev.lastPromotedBundleHash(), prev.archivedAt(), prev.archiveExpiresAt(), prev.archivePath(),
                        prev.archiveSizeBytes(), prev.archiveSha256(), prev.droppedAt(), prev.restoredBannerPending(),
                        prev.liveNotifiedAt(), prev.wakeToken(), prev.wakeExpiresAt(), null, null));
            }
        }

        @Override
        public synchronized boolean consumeRestoredBanner(String tenantId) {
            SandboxPruningState prev = states.get(tenantId);
            if (prev == null || !prev.restoredBannerPending()) {
                return false;
            }
            states.put(tenantId, new SandboxPruningState(tenantId, prev.lastLoginAt(), prev.idleWarnedAt(),
                    prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                    prev.lastHiddenAt(), prev.lastUndoneAt(), prev.lastStage(), prev.nextAction(), prev.nextActionAt(),
                    prev.dryRunWouldAction(), prev.dryRunWouldAt(), prev.lastEvaluatedAt(),
                    prev.lastPromotedBundleHash(), prev.archivedAt(), prev.archiveExpiresAt(), prev.archivePath(),
                    prev.archiveSizeBytes(), prev.archiveSha256(), prev.droppedAt(), false, prev.liveNotifiedAt(),
                    prev.wakeToken(), prev.wakeExpiresAt(), prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            return true;
        }

        @Override
        public synchronized List<String> claimBatch(String claimToken, Instant now, Instant expiresAt, Instant evaluateBefore, int limit) {
            List<String> eligible = states.values().stream()
                    .filter(s -> {
                        Instant exp = claimExpires.get(s.tenantId());
                        return exp == null || !exp.isAfter(now);
                    })
                    .filter(s -> s.wakeExpiresAt() == null || !s.wakeExpiresAt().isAfter(now))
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
        public synchronized void saveEvaluation(EvaluationUpdate u, String claimToken) {
            if (!claimToken.equals(claimTokens.get(u.tenantId()))) {
                return;
            }
            SandboxPruningState prev = states.get(u.tenantId());
            states.put(u.tenantId(), new SandboxPruningState(
                    u.tenantId(), prev.lastLoginAt(), prev.idleWarnedAt(),
                    prev.promoteWarn1At(), prev.promoteWarn2At(), prev.promoteDeadlineNotifiedAt(),
                    prev.lastHiddenAt(), prev.lastUndoneAt(),
                    u.lastStage(), u.nextAction(), u.nextActionAt(),
                    u.dryRunWouldAction(), u.dryRunWouldAt(), u.lastEvaluatedAt(),
                    prev.lastPromotedBundleHash(), prev.archivedAt(), prev.archiveExpiresAt(), prev.archivePath(),
                    prev.archiveSizeBytes(), prev.archiveSha256(), prev.droppedAt(), prev.restoredBannerPending(),
                    prev.liveNotifiedAt(), prev.wakeToken(), prev.wakeExpiresAt(),
                    prev.restoredArchivePath(), prev.restoredArchiveDeleteAfter()));
            releaseClaim(u.tenantId(), claimToken);
        }

        @Override
        public synchronized void releaseClaim(String tenantId, String claimToken) {
            if (claimToken.equals(claimTokens.get(tenantId))) {
                claimTokens.remove(tenantId);
                claimExpires.remove(tenantId);
            }
        }
    }
}
