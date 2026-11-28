package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.mail.AccountMailOutboxPort;
import es.brasatech.fastbite.application.tenant.SandboxPruningService;
import es.brasatech.fastbite.application.tenant.SandboxPruningStore;
import es.brasatech.fastbite.domain.tenant.SandboxPruningAction;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettings;
import es.brasatech.fastbite.domain.tenant.SandboxPruningSettingsAudit;
import es.brasatech.fastbite.domain.tenant.SandboxPruningStage;
import es.brasatech.fastbite.domain.tenant.SandboxPruningState;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SandboxPruningJdbcAdapterTest {

    private static JdbcDataSource freshDb(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static void migratePlatform(JdbcDataSource ds) {
        String[] locations = {"classpath:db/migration/platform"};
        Flyway.configure()
                .dataSource(ds)
                .defaultSchema("PUBLIC")
                .schemas("PUBLIC")
                .locations(locations)
                .resourceProvider(new MigrationResourceProvider(locations))
                .javaMigrationClassProvider(List::of)
                .javaMigrations(new V22__Platform_users_and_drop_restaurant_tables())
                .load()
                .migrate();
    }

    @Test
    void v47DefaultsBatchClaimClearsLeaseAndPreservesConcurrentLogin() throws Exception {
        JdbcDataSource ds = freshDb("v47_pruning");
        migratePlatform(ds);
        SandboxPruningJdbcAdapter adapter = new SandboxPruningJdbcAdapter(ds);

        SandboxPruningSettings defaults = adapter.loadSettings();
        assertThat(defaults.dryRun()).isTrue();
        assertThat(defaults.undoGraceDays()).isEqualTo(7);

        Instant t0 = Instant.parse("2026-06-01T12:00:00Z");
        adapter.saveSettings(
                new SandboxPruningSettings(false, 20, 30, 45, 55, 60, 7, 10, "brasatech", t0),
                "brasatech", t0, "undoGraceDays: 7 -> 10");
        assertThat(adapter.loadSettings().undoGraceDays()).isEqualTo(10);
        List<SandboxPruningSettingsAudit> audits = adapter.listAudit(10);
        assertThat(audits).hasSize(1);

        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO public.tenant_locations (id, owner_username, tenant_id, plan) VALUES ('l1', 'ana', 'bistro', 'RESTAURANT')")) {
            ps.executeUpdate();
        }

        // Batch claim claims 'bistro'; second concurrent instance gets empty list
        List<String> first = adapter.claimBatch("tok-1", t0, t0.plus(15, ChronoUnit.MINUTES), t0.minus(6, ChronoUnit.HOURS), 20);
        assertThat(first).containsExactly("bistro");
        assertThat(adapter.claimBatch("tok-2", t0.plusSeconds(10), t0.plus(16, ChronoUnit.MINUTES), t0.minus(6, ChronoUnit.HOURS), 20)).isEmpty();

        // Concurrent login arrives AFTER t0 while job is running; saveEvaluation must NOT clobber it!
        Instant newerLogin = t0.plusSeconds(5);
        adapter.recordLogin("bistro", newerLogin);
        adapter.saveEvaluation(new SandboxPruningStore.EvaluationUpdate(
                "bistro", t0, null, null, null, null,
                SandboxPruningStage.IDLE_WARNING, SandboxPruningAction.HIDE_IDLE, t0.plus(7, ChronoUnit.DAYS),
                null, null, t0), "tok-1");

        SandboxPruningState saved = adapter.findState("bistro").orElseThrow();
        assertThat(saved.lastLoginAt()).isEqualTo(newerLogin);
        // idle_warned_at was NOT written because last_login_at > newIdleWarnedAt!
        assertThat(saved.idleWarnedAt()).isNull();

        // Cooldown of 6h prevents immediate re-claim; after 7h it is claimable again
        assertThat(adapter.claimBatch("tok-3", t0.plus(1, ChronoUnit.HOURS), t0.plus(2, ChronoUnit.HOURS), t0.minus(5, ChronoUnit.HOURS), 20)).isEmpty();
        assertThat(adapter.claimBatch("tok-4", t0.plus(7, ChronoUnit.HOURS), t0.plus(8, ChronoUnit.HOURS), t0.plus(1, ChronoUnit.HOURS), 20))
                .containsExactly("bistro");

        adapter.deleteState("bistro");
        assertThat(adapter.findState("bistro")).isEmpty();
    }

    @Test
    void orphanStateRowsDoNotStarveLiveLocations() throws Exception {
        JdbcDataSource ds = freshDb("v47_orphans");
        migratePlatform(ds);
        SandboxPruningJdbcAdapter adapter = new SandboxPruningJdbcAdapter(ds);
        Instant t0 = Instant.parse("2026-06-01T12:00:00Z");

        try (Connection c = ds.getConnection()) {
            // 25 orphan state rows (no matching tenant_locations row)
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO public.sandbox_pruning_state (tenant_id) VALUES (?)")) {
                for (int i = 0; i < 25; i++) {
                    ps.setString(1, String.format("orphan%02d", i));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            // 1 real live location
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO public.tenant_locations (id, owner_username, tenant_id, plan) VALUES ('l1', 'ana', 'zzzlive', 'RESTAURANT')")) {
                ps.executeUpdate();
            }
        }

        List<String> claimed = adapter.claimBatch("tok-1", t0, t0.plus(15, ChronoUnit.MINUTES), t0.minus(6, ChronoUnit.HOURS), 20);
        assertThat(claimed).containsExactly("zzzlive");
    }

    @Test
    void outboxStoresPayloadAndAllowsHiddenNoticeEvenWhenPendingDelete() throws Exception {
        JdbcDataSource ds = freshDb("v47_pruning_outbox");
        migratePlatform(ds);
        Instant now = Instant.parse("2026-06-01T12:00:00Z");

        try (Connection c = ds.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO public.users (id, username, password, full_name, email, email_verified_at, active, account_language) "
                            + "VALUES ('u1', 'ana', 'hash', 'Ana', 'ana@example.test', ?, TRUE, 'es')")) {
                ps.setLong(1, now.toEpochMilli());
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO public.tenant_locations (id, owner_username, tenant_id, plan, pending_delete_at, erase_after) "
                            + "VALUES ('l1', 'ana', 'bistro', 'RESTAURANT', ?, ?)")) {
                ps.setTimestamp(1, Timestamp.from(now));
                ps.setTimestamp(2, Timestamp.from(now.plus(7, ChronoUnit.DAYS)));
                ps.executeUpdate();
            }
        }

        AccountMailOutboxJdbcAdapter outbox = new AccountMailOutboxJdbcAdapter(ds);
        String payload = "undo=7;date=08/06/2026";
        assertThat(outbox.enqueueSandboxPruningNotice("bistro", SandboxPruningService.PURPOSE_HIDDEN, payload, now)).isTrue();

        Optional<AccountMailOutboxPort.Claim> claimed = outbox.claimSandboxPruning(now);
        assertThat(claimed).isPresent();
        assertThat(claimed.get().purpose()).isEqualTo(SandboxPruningService.PURPOSE_HIDDEN);
        assertThat(claimed.get().payload()).isEqualTo(payload);

        Optional<AccountMailOutboxPort.Recipient> recipient = outbox.issue(claimed.get(), "hash", now);
        assertThat(recipient).isPresent();
        assertThat(recipient.get().email()).isEqualTo("ana@example.test");
    }

    @Test
    void v48LiveSettingsArchiveStateAndOneTimeRestoredBannerPersistCleanly() throws Exception {
        JdbcDataSource ds = freshDb("v48_live_pruning");
        migratePlatform(ds);
        SandboxPruningJdbcAdapter adapter = new SandboxPruningJdbcAdapter(ds);
        Instant t0 = Instant.parse("2026-06-01T12:00:00Z");

        SandboxPruningSettings defaults = adapter.loadSettings();
        assertThat(defaults.liveIdleDays()).isEqualTo(30);
        assertThat(defaults.archiveRetentionMonths()).isEqualTo(12);

        adapter.saveSettings(
                new SandboxPruningSettings(false, 26, 33, 45, 55, 60, 7, 7, 45, 18, "brasatech", t0),
                "brasatech", t0, "liveIdleDays: 30 -> 45; archiveRetentionMonths: 12 -> 18");
        SandboxPruningSettings updated = adapter.loadSettings();
        assertThat(updated.liveIdleDays()).isEqualTo(45);
        assertThat(updated.archiveRetentionMonths()).isEqualTo(18);

        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO public.tenant_locations (id, owner_username, tenant_id, plan) VALUES ('l1', 'ana', 'bistro', 'RESTAURANT')")) {
            ps.executeUpdate();
        }

        adapter.recordPromotedBundleHash("bistro", "0123456789abcdef");
        assertThat(adapter.findState("bistro").orElseThrow().lastPromotedBundleHash()).isEqualTo("0123456789abcdef");

        List<String> claimed = adapter.claimBatch("tok-a", t0, t0.plus(15, ChronoUnit.MINUTES), t0.minus(6, ChronoUnit.HOURS), 20);
        assertThat(claimed).containsExactly("bistro");
        Instant exp = t0.plus(365, ChronoUnit.DAYS);
        // Wrong claim token, mismatched last_login_at, OR expired claim lease MUST return false!
        assertThat(adapter.markLiveArchived("bistro", null, t0, exp, "bistro/bad.zip", 10L, "sha", t0, t0, t0, "wrong-tok")).isFalse();
        assertThat(adapter.markLiveArchived("bistro", t0.minusSeconds(1), t0, exp, "bistro/bad.zip", 10L, "sha", t0, t0, t0, "tok-a")).isFalse();
        assertThat(adapter.markLiveArchived("bistro", null, t0, exp, "bistro/bad.zip", 10L, "sha", t0, t0, t0.plus(15, ChronoUnit.MINUTES), "tok-a")).isFalse();
        assertThat(adapter.markLiveDropped("bistro", null, t0, t0, t0.plus(16, ChronoUnit.MINUTES), "tok-a")).isFalse();
        assertThat(adapter.markLiveArchived("bistro", null, t0, exp, "bistro/arch1.zip", 4096L, "sha256hex", t0, t0, t0, "tok-a")).isTrue();

        SandboxPruningState archived = adapter.findState("bistro").orElseThrow();
        assertThat(archived.isArchived()).isTrue();
        assertThat(archived.archivePath()).isEqualTo("bistro/arch1.zip");
        assertThat(archived.archiveSizeBytes()).isEqualTo(4096L);
        assertThat(archived.archiveSha256()).isEqualTo("sha256hex");
        assertThat(archived.archiveExpiresAt()).isEqualTo(exp);
        assertThat(archived.lastStage()).isEqualTo(SandboxPruningStage.ARCHIVED);

        // While claim_token is still held (between commit and drop), claimWake MUST return false!
        assertThat(adapter.claimWake("bistro", "wake-early", t0.plusSeconds(1), t0.plus(15, ChronoUnit.MINUTES))).isFalse();
        adapter.releaseClaim("bistro", "tok-a");

        // Multi-instance wake lock: first caller wins, second caller loses, renewWake works only for holder, and claimBatch skips active wake!
        Instant tWake = t0.plus(1, ChronoUnit.DAYS);
        assertThat(adapter.claimWake("bistro", "wake-1", tWake, tWake.plus(15, ChronoUnit.MINUTES))).isTrue();
        assertThat(adapter.claimWake("bistro", "wake-2", tWake.plusSeconds(1), tWake.plus(16, ChronoUnit.MINUTES))).isFalse();
        assertThat(adapter.renewWake("bistro", "wake-2", tWake.plus(20, ChronoUnit.MINUTES))).isFalse();
        assertThat(adapter.renewWake("bistro", "wake-1", tWake.plus(20, ChronoUnit.MINUTES))).isTrue();
        assertThat(adapter.claimBatch("tok-job", tWake.plusSeconds(2), tWake.plus(15, ChronoUnit.MINUTES), tWake.minus(6, ChronoUnit.HOURS), 20)).isEmpty();

        // Wrong wake_token cannot mark awake; winning wake_token marks awake WITHOUT resetting last_login_at (J58) and schedules 7-day zip cleanup!
        Instant deleteAfter = tWake.plus(7, ChronoUnit.DAYS);
        assertThat(adapter.markAwakeFromArchive("bistro", "wake-2", "bistro/arch1.zip", deleteAfter, tWake)).isFalse();
        assertThat(adapter.markAwakeFromArchive("bistro", "wake-1", "bistro/arch1.zip", deleteAfter, tWake)).isTrue();
        SandboxPruningState awake = adapter.findState("bistro").orElseThrow();
        assertThat(awake.isArchived()).isFalse();
        assertThat(awake.isSleeping()).isFalse();
        assertThat(awake.lastLoginAt()).isNull();
        assertThat(awake.restoredBannerPending()).isTrue();
        assertThat(awake.restoredArchivePath()).isEqualTo("bistro/arch1.zip");
        assertThat(adapter.findExpiredRestoredArchives(deleteAfter.minusSeconds(1), 10)).isEmpty();
        assertThat(adapter.findExpiredRestoredArchives(deleteAfter, 10))
                .containsExactly(new SandboxPruningStore.RestoredArchiveCleanup("bistro", "bistro/arch1.zip"));
        adapter.clearRestoredArchive("bistro", "bistro/arch1.zip");
        assertThat(adapter.findExpiredRestoredArchives(deleteAfter.plusSeconds(1), 10)).isEmpty();

        assertThat(adapter.consumeRestoredBanner("bistro")).isTrue();
        assertThat(adapter.consumeRestoredBanner("bistro")).isFalse();
    }
}
