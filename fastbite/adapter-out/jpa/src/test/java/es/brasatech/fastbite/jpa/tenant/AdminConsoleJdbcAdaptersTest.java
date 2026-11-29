package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.PendingSandboxOwnerDeletionPort;
import es.brasatech.fastbite.application.platform.PlatformAdminQueryPort;
import es.brasatech.fastbite.domain.tenant.AdminAuditEntry;
import es.brasatech.fastbite.domain.tenant.JobRunRecord;
import es.brasatech.fastbite.domain.tenant.PendingOwnerDeletion;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AdminConsoleJdbcAdaptersTest {

    private JdbcDataSource ds;
    private AdminAuditJdbcAdapter auditAdapter;
    private JobRunHistoryJdbcAdapter jobHistoryAdapter;
    private OwnerDeletionJdbcAdapter ownerDeletionAdapter;
    private PendingSandboxOwnerDeletionJdbcAdapter pendingSyncAdapter;
    private PlatformAdminQueryJdbcAdapter queryAdapter;

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:admin_console_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        // Run the real Flyway platform migrations (up to V52) so every real table & column exists!
        new TenantMigrationService(ds).migrateAll(false);

        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO public.users (id, username, password, full_name, active, email) VALUES ('u1', 'alice', 'pw', 'Alice', TRUE, 'alice@example.com')");
            s.execute("INSERT INTO public.user_roles (user_id, role) VALUES ('u1', 'OWNER')");
            s.execute("INSERT INTO public.owner_appearance (owner_username, theme_id) VALUES ('alice', 'cafe')");
            s.execute("INSERT INTO public.legal_acceptances (id, username, document, version, accepted_at) VALUES ('la1', 'alice', 'TERMS', 'v1', CURRENT_TIMESTAMP)");
            s.execute("INSERT INTO public.account_tokens (token_hash, purpose, subject_type, subject_id, email, created_at, expires_at) VALUES ('hash1', 'VERIFY', 'OWNER', 'alice', 'alice@example.com', 1000, 9999)");
            s.execute("INSERT INTO public.account_tokens (token_hash, purpose, subject_type, subject_id, email, created_at, expires_at) VALUES ('hash2', 'OWNER_SETUP', 'SETUP', 'chk1', 'alice@example.com', 1000, 9999)");
            s.execute("INSERT INTO public.account_email_limits (id, subject_key, purpose, sent_at) VALUES ('lim1', 'alice', 'PASSWORD_RESET', 1000)");
            s.execute("INSERT INTO public.account_email_limits (id, subject_key, purpose, sent_at) VALUES ('lim2', 'alice@example.com', 'VERIFY', 1000)");
            s.execute("INSERT INTO public.owner_setup_tokens (checkout_id, tenant_id, username, email, user_id, expires_at, completed) VALUES ('chk1', 'bistro', 'alice', 'alice@example.com', 'u1', 9999, TRUE)");
            s.execute("INSERT INTO public.tenant_locations (id, owner_username, tenant_id, plan, custom_domain) VALUES ('loc1', 'alice', 'bistro', 'RESTAURANT', 'bistro.example')");
            s.execute("INSERT INTO public.fiscal_issuers (tax_id, tenant_id, first_seen_at) VALUES ('B12345674', 'bistro', CURRENT_TIMESTAMP)");
        }

        auditAdapter = new AdminAuditJdbcAdapter(ds);
        jobHistoryAdapter = new JobRunHistoryJdbcAdapter(ds);
        ownerDeletionAdapter = new OwnerDeletionJdbcAdapter(ds);
        pendingSyncAdapter = new PendingSandboxOwnerDeletionJdbcAdapter(ds);
        queryAdapter = new PlatformAdminQueryJdbcAdapter(ds);
    }

    @Test
    void auditLogRecordsFiltersAndEscapesLikeWildcards() {
        Instant t1 = Instant.parse("2026-11-29T10:00:00Z");
        Instant t2 = Instant.parse("2026-11-29T10:05:00Z");
        auditAdapter.record("brasatech", "TRIAL_EXTEND", "alice", "bistro", "trial", "+14 days", "pilot", t1);
        auditAdapter.record("ops_2", "OWNER_DELETE_REQUEST", "bob%test", null, "ACTIVE", "PENDING_DELETE", "gdpr", t2);

        List<AdminAuditEntry> all = auditAdapter.listRecent(null, null, null, 200);
        assertThat(all).hasSize(2);
        assertThat(all.getFirst().adminUsername()).isEqualTo("ops_2");

        // Wildcard characters % and _ must be escaped literally
        assertThat(auditAdapter.listRecent(null, "%", null, 200)).hasSize(1);
        assertThat(auditAdapter.listRecent("_", null, null, 200)).hasSize(1);
        assertThat(auditAdapter.listRecent(null, null, "bistro", 200)).hasSize(1);
    }

    @Test
    void jobRunHistoryUpsertsAndCountsFailedJobs() {
        Instant t1 = Instant.parse("2026-11-29T10:00:00Z");
        Instant t2 = Instant.parse("2026-11-29T10:05:00Z");
        jobHistoryAdapter.record("verifactu_submission", t1, "OK", "submitted=3", null, 120L);
        jobHistoryAdapter.record("sandbox_provisioning", t1, "ERROR", null, "timeout", 5000L);
        jobHistoryAdapter.record("verifactu_submission", t2, "OK", "submitted=5", null, 95L);

        List<JobRunRecord> runs = jobHistoryAdapter.listAll();
        assertThat(runs).hasSize(2);
        assertThat(jobHistoryAdapter.countFailed()).isEqualTo(1L);
        assertThat(runs.stream().filter(r -> r.jobName().equals("verifactu_submission")).findFirst().orElseThrow().lastSummary())
                .isEqualTo("submitted=5");
    }

    @Test
    void ownerDeletionLifecycleAtomicallyErasesRealTablesAndFreesUsernameAndEmail() throws Exception {
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        Instant eraseAfter = now.plus(7, ChronoUnit.DAYS);
        assertThat(ownerDeletionAdapter.ownerExists("alice")).isTrue();

        ownerDeletionAdapter.scheduleDeletion("alice", "brasatech", "Requested", now, eraseAfter);
        PendingOwnerDeletion pending = ownerDeletionAdapter.findPending("alice").orElseThrow();
        assertThat(pending.pending()).isTrue();

        // Conditional cancel fails once erase_after has elapsed
        Instant afterWindow = eraseAfter.plusSeconds(10);
        assertThat(ownerDeletionAdapter.cancelDeletion("alice", afterWindow)).isFalse();

        assertThat(ownerDeletionAdapter.dueForErase(afterWindow, 10)).hasSize(1);
        assertThat(ownerDeletionAdapter.claimForErase("alice", "tok-1", afterWindow, afterWindow.plusSeconds(900))).isTrue();
        // Conditional cancel also fails while an active claim is held
        assertThat(ownerDeletionAdapter.cancelDeletion("alice", now.plusSeconds(10))).isFalse();
        assertThat(ownerDeletionAdapter.claimForErase("alice", "tok-2", afterWindow, afterWindow.plusSeconds(900))).isFalse();

        // Wrong claim token refuses to erase
        assertThat(ownerDeletionAdapter.eraseClaimedOwnerAccount("alice", "wrong-tok", afterWindow)).isFalse();
        assertThat(ownerDeletionAdapter.ownerExists("alice")).isTrue();

        // Matching claim token atomically marks erased and deletes users + dependent rows
        assertThat(ownerDeletionAdapter.eraseClaimedOwnerAccount("alice", "tok-1", afterWindow)).isTrue();
        assertThat(ownerDeletionAdapter.ownerExists("alice")).isFalse();

        // Checkout-keyed account_tokens and account_email_limits are also deleted
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            try (var r1 = s.executeQuery("SELECT COUNT(*) FROM public.account_tokens WHERE token_hash IN ('hash1','hash2')")) {
                r1.next();
                assertThat(r1.getInt(1)).isZero();
            }
            try (var r2 = s.executeQuery("SELECT COUNT(*) FROM public.account_email_limits WHERE id IN ('lim1','lim2')")) {
                r2.next();
                assertThat(r2.getInt(1)).isZero();
            }
        }

        // Username and email are freed and can be re-registered immediately
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO public.users (id, username, password, full_name, active, email) VALUES ('u2', 'alice', 'pw2', 'Alice 2', TRUE, 'alice@example.com')");
        }
        assertThat(ownerDeletionAdapter.ownerExists("alice")).isTrue();
    }

    @Test
    void pendingSandboxOwnerDeletionQueueUsesClaimTokenAndDbMonotonicSeq() {
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        long seq1 = pendingSyncAdapter.enqueue("alice", PendingSandboxOwnerDeletionPort.Action.HIDE, now.plus(7, ChronoUnit.DAYS), null, now, now);
        assertThat(seq1).isEqualTo(1L);
        assertThat(pendingSyncAdapter.claim("alice", "claim-hide", now, now.minusSeconds(900))).isTrue();

        // Newer UNDO arrives while HIDE is in flight: DB increments seq and clears claim_token
        long seq2 = pendingSyncAdapter.enqueue("alice", PendingSandboxOwnerDeletionPort.Action.UNDO, null, null, now.plusSeconds(1), now.plusSeconds(1));
        assertThat(seq2).isEqualTo(2L);

        // Stale HIDE finishing must NOT delete the newer UNDO row!
        assertThat(pendingSyncAdapter.markDone("alice", "claim-hide")).isFalse();
        assertThat(pendingSyncAdapter.countPending()).isEqualTo(1L);

        List<PendingSandboxOwnerDeletionPort.PendingOwnerSync> due = pendingSyncAdapter.due(now.plusSeconds(2), 10);
        assertThat(due).hasSize(1);
        assertThat(due.getFirst().action()).isEqualTo(PendingSandboxOwnerDeletionPort.Action.UNDO);
        assertThat(due.getFirst().seq()).isEqualTo(2L);

        assertThat(pendingSyncAdapter.claim("alice", "claim-undo", now.plusSeconds(2), now.minusSeconds(900))).isTrue();
        assertThat(pendingSyncAdapter.markDone("alice", "claim-undo")).isTrue();
        assertThat(pendingSyncAdapter.countPending()).isEqualTo(0L);

        // Sandbox watermark records monotonically highest sequence
        assertThat(ownerDeletionAdapter.findSandboxUndoWatermark("alice")).isEqualTo(0L);
        ownerDeletionAdapter.recordSandboxUndoWatermark("alice", 10L, now);
        ownerDeletionAdapter.recordSandboxUndoWatermark("alice", 5L, now.plusSeconds(1));
        assertThat(ownerDeletionAdapter.findSandboxUndoWatermark("alice")).isEqualTo(10L);
    }

    @Test
    void queryAdapterProvidesBoundedPagedSearchHomeCountsAndSingleRowMetadata() {
        PlatformAdminQueryPort.PagedResult<PlatformAdminQueryPort.DirectoryLocationItem> byNif =
                queryAdapter.searchLocations("B12345674", 1, 25);
        assertThat(byNif.totalCount()).isEqualTo(1);
        assertThat(byNif.items().getFirst().tenantId()).isEqualTo("bistro");

        PlatformAdminQueryPort.PagedResult<PlatformAdminQueryPort.DirectoryOwnerItem> byEmail =
                queryAdapter.searchOwners("alice@example.com", 1, 25);
        assertThat(byEmail.totalCount()).isEqualTo(1);
        assertThat(byEmail.items().getFirst().username()).isEqualTo("alice");
        assertThat(byEmail.items().getFirst().locationCount()).isEqualTo(1);

        PlatformAdminQueryPort.HomeCounts counts = queryAdapter.homeCounts(true, false, Instant.now());
        assertThat(counts.ownerCount()).isEqualTo(1L);
        assertThat(counts.totalLocations()).isEqualTo(1L);
        assertThat(counts.verifactuHolds()).isEqualTo(1L);

        assertThat(queryAdapter.findLocationMetadata("bistro")).isPresent();
        assertThat(queryAdapter.findLocationMetadata("unknown")).isEmpty();
    }
}
