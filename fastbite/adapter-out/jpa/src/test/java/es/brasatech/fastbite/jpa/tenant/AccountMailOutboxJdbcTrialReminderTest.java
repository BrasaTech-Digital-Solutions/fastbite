package es.brasatech.fastbite.jpa.tenant;

import es.brasatech.fastbite.application.mail.AccountMailOutboxPort;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AccountMailOutboxJdbcTrialReminderTest {

    private static final Instant START = Instant.parse("2026-11-01T10:00:00Z");
    private static final Instant END = START.plus(30, ChronoUnit.DAYS);

    private JdbcTemplate jdbc;
    private AccountMailOutboxJdbcAdapter adapter;

    @BeforeEach
    void setUp() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:trial_reminder_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        new TenantMigrationService(ds).migrateAll(false);
        jdbc = new JdbcTemplate(ds);
        adapter = new AccountMailOutboxJdbcAdapter(ds);
        jdbc.update("INSERT INTO public.users (id, username, password, active, tenant_id, email, email_verified_at, account_language) VALUES ('u1', 'ana', 'hash', TRUE, 'lacasita', 'ana@example.test', ?, 'pt')",
                START.toEpochMilli());
        jdbc.update("INSERT INTO public.tenant_locations (id, owner_username, tenant_id, plan) VALUES ('l1', 'ana', 'lacasita', 'RESTAURANT')");
        jdbc.update("INSERT INTO public.tenant_billing (tenant_id, billing_key, status, trial_started_at) VALUES ('lacasita', 'bk', 'LOCAL_TRIAL', ?)",
                Timestamp.from(START));
    }

    @Test
    void stampsAndQueuesEachReminderOnceAndDeliversItInTheOwnersLanguage() {
        Instant weekBefore = END.minus(6, ChronoUnit.DAYS);
        assertThat(adapter.enqueueTrialReminder("lacasita", "TRIAL_REMINDER_7D", END, "days=7;date=01/12/2026", weekBefore)).isTrue();
        // A second instance (or the next run) finds the stamp and queues nothing.
        assertThat(adapter.enqueueTrialReminder("lacasita", "TRIAL_REMINDER_7D", END, "days=7;date=01/12/2026", weekBefore.plusSeconds(60))).isFalse();
        assertThat(jdbc.queryForObject("SELECT trial_reminder_7d_sent_at FROM public.tenant_billing WHERE tenant_id = 'lacasita'", Timestamp.class))
                .isEqualTo(Timestamp.from(weekBefore));

        var claim = adapter.claimForSubject("lacasita", weekBefore.plusSeconds(120)).orElseThrow();
        assertThat(claim.purpose()).isEqualTo("TRIAL_REMINDER_7D");
        assertThat(claim.payload()).isEqualTo("days=7;date=01/12/2026");
        assertThat(adapter.issue(claim, "unused", weekBefore.plusSeconds(120)))
                .contains(new AccountMailOutboxPort.Recipient("ana@example.test", "ana", "pt"));

        Instant dayBefore = END.minus(20, ChronoUnit.HOURS);
        assertThat(adapter.enqueueTrialReminder("lacasita", "TRIAL_REMINDER_1D", END, "days=1;date=01/12/2026", dayBefore)).isTrue();
        assertThat(adapter.enqueueTrialReminder("lacasita", "TRIAL_REMINDER_1D", END, "days=1;date=01/12/2026", dayBefore.plusSeconds(60))).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM public.account_email_outbox WHERE subject_id = 'lacasita'", Integer.class)).isEqualTo(2);
    }

    @Test
    void anExtendedTrialIsRemindedAgainAndASubscribedLocationIsNot() {
        Instant weekBefore = END.minus(6, ChronoUnit.DAYS);
        assertThat(adapter.enqueueTrialReminder("lacasita", "TRIAL_REMINDER_7D", END, "days=7", weekBefore)).isTrue();
        Instant newEnd = END.plus(14, ChronoUnit.DAYS);
        assertThat(adapter.enqueueTrialReminder("lacasita", "TRIAL_REMINDER_7D", newEnd, "days=7", newEnd.minus(6, ChronoUnit.DAYS))).isTrue();

        jdbc.update("UPDATE public.tenant_billing SET status = 'active' WHERE tenant_id = 'lacasita'");
        assertThat(adapter.enqueueTrialReminder("lacasita", "TRIAL_REMINDER_1D", newEnd, "days=1", newEnd.minus(20, ChronoUnit.HOURS))).isFalse();
        // A reminder queued before the owner subscribed is cancelled at delivery.
        var claim = adapter.claimForSubject("lacasita", newEnd).orElseThrow();
        assertThat(adapter.issue(claim, "unused", newEnd)).isEmpty();
    }
}
