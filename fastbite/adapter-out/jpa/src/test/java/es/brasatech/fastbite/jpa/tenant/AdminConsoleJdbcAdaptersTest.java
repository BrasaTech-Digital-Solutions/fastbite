package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.platform.PendingSandboxOwnerDeletionPort;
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

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:admin_console_" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("""
                    CREATE TABLE IF NOT EXISTS public.users (
                        id VARCHAR(36) PRIMARY KEY,
                        username VARCHAR(255) NOT NULL UNIQUE,
                        password VARCHAR(255) NOT NULL,
                        full_name VARCHAR(255),
                        active BOOLEAN NOT NULL DEFAULT TRUE,
                        email VARCHAR(254) UNIQUE
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS public.admin_audit_log (
                        id UUID PRIMARY KEY,
                        admin_username VARCHAR(160) NOT NULL,
                        action_type VARCHAR(64) NOT NULL,
                        target_owner VARCHAR(160),
                        target_tenant VARCHAR(160),
                        summary_old VARCHAR(1000),
                        summary_new VARCHAR(1000),
                        reason VARCHAR(500),
                        created_at TIMESTAMP WITH TIME ZONE NOT NULL
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS public.job_last_runs (
                        job_name VARCHAR(64) PRIMARY KEY,
                        last_run_at TIMESTAMP WITH TIME ZONE NOT NULL,
                        last_status VARCHAR(24) NOT NULL,
                        last_summary VARCHAR(500),
                        last_error VARCHAR(1000),
                        duration_ms BIGINT NOT NULL DEFAULT 0
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS public.pending_owner_deletions (
                        owner_username VARCHAR(160) PRIMARY KEY,
                        requested_by VARCHAR(160) NOT NULL,
                        reason VARCHAR(500) NOT NULL,
                        requested_at TIMESTAMP WITH TIME ZONE NOT NULL,
                        erase_after TIMESTAMP WITH TIME ZONE NOT NULL,
                        erased_at TIMESTAMP WITH TIME ZONE,
                        claim_token VARCHAR(64),
                        claim_expires_at TIMESTAMP WITH TIME ZONE
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS public.pending_sandbox_owner_deletions (
                        owner_username VARCHAR(160) PRIMARY KEY,
                        action VARCHAR(16) NOT NULL,
                        erase_after TIMESTAMP WITH TIME ZONE,
                        attempts INT NOT NULL DEFAULT 0,
                        next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL,
                        claimed_at TIMESTAMP WITH TIME ZONE,
                        last_error VARCHAR(500),
                        created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                        updated_at TIMESTAMP WITH TIME ZONE NOT NULL
                    )
                    """);
            s.execute("INSERT INTO public.users (id, username, password, full_name, active, email) VALUES ('u1', 'alice', 'pw', 'Alice', TRUE, 'alice@example.com')");
        }

        auditAdapter = new AdminAuditJdbcAdapter(ds);
        jobHistoryAdapter = new JobRunHistoryJdbcAdapter(ds);
        ownerDeletionAdapter = new OwnerDeletionJdbcAdapter(ds);
        pendingSyncAdapter = new PendingSandboxOwnerDeletionJdbcAdapter(ds);
    }

    @Test
    void auditLogRecordsAndFiltersByAdminOwnerAndLocation() {
        Instant t1 = Instant.parse("2026-11-29T10:00:00Z");
        Instant t2 = Instant.parse("2026-11-29T10:05:00Z");
        auditAdapter.record("brasatech", "TRIAL_EXTEND", "alice", "bistro", "trial", "+14 days", "pilot", t1);
        auditAdapter.record("ops2", "OWNER_DELETE_REQUEST", "bob", null, "ACTIVE", "PENDING_DELETE", "gdpr", t2);

        List<AdminAuditEntry> all = auditAdapter.listRecent(null, null, null, 200);
        assertThat(all).hasSize(2);
        assertThat(all.getFirst().adminUsername()).isEqualTo("ops2");

        assertThat(auditAdapter.listRecent("brasatech", null, null, 200)).hasSize(1);
        assertThat(auditAdapter.listRecent(null, "alice", null, 200)).hasSize(1);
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
    void ownerDeletionLifecycleFreesUsernameAndEmailOnErase() throws Exception {
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        Instant eraseAfter = now.plus(7, ChronoUnit.DAYS);
        assertThat(ownerDeletionAdapter.ownerExists("alice")).isTrue();

        ownerDeletionAdapter.scheduleDeletion("alice", "brasatech", "Requested", now, eraseAfter);
        OptionalAssert: {
            PendingOwnerDeletion pending = ownerDeletionAdapter.findPending("alice").orElseThrow();
            assertThat(pending.pending()).isTrue();
            assertThat(pending.eraseAfter()).isEqualTo(eraseAfter);
        }

        Instant afterWindow = eraseAfter.plusSeconds(10);
        assertThat(ownerDeletionAdapter.dueForErase(afterWindow, 10)).hasSize(1);
        assertThat(ownerDeletionAdapter.claimForErase("alice", "tok-1", afterWindow, afterWindow.plusSeconds(900))).isTrue();
        assertThat(ownerDeletionAdapter.claimForErase("alice", "tok-2", afterWindow, afterWindow.plusSeconds(900))).isFalse();

        ownerDeletionAdapter.eraseOwnerAccount("alice");
        ownerDeletionAdapter.markErased("alice", afterWindow);
        assertThat(ownerDeletionAdapter.ownerExists("alice")).isFalse();

        // Username and email are freed and can be re-registered immediately
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO public.users (id, username, password, full_name, active, email) VALUES ('u2', 'alice', 'pw2', 'Alice 2', TRUE, 'alice@example.com')");
        }
        assertThat(ownerDeletionAdapter.ownerExists("alice")).isTrue();
    }

    @Test
    void pendingSandboxOwnerDeletionQueueIsIdempotentAndTracksCount() {
        Instant now = Instant.parse("2026-11-29T10:00:00Z");
        pendingSyncAdapter.enqueue("alice", PendingSandboxOwnerDeletionPort.Action.HIDE, now.plus(7, ChronoUnit.DAYS), "down", now, now);
        pendingSyncAdapter.enqueue("alice", PendingSandboxOwnerDeletionPort.Action.ERASE, null, "still down", now.plusSeconds(5), now.plusSeconds(5));

        assertThat(pendingSyncAdapter.countPending()).isEqualTo(1L);
        List<PendingSandboxOwnerDeletionPort.PendingOwnerSync> due = pendingSyncAdapter.due(now.plusSeconds(10), 10);
        assertThat(due).hasSize(1);
        assertThat(due.getFirst().action()).isEqualTo(PendingSandboxOwnerDeletionPort.Action.ERASE);

        assertThat(pendingSyncAdapter.claim("alice", now.plusSeconds(10), now.minusSeconds(900))).isTrue();
        pendingSyncAdapter.markDone("alice");
        assertThat(pendingSyncAdapter.countPending()).isEqualTo(0L);
    }
}
