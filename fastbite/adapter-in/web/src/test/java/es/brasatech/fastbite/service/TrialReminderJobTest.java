package es.brasatech.fastbite.service;

import es.brasatech.fastbite.application.mail.AccountMailOutboxPort;
import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.tenant.BillingPort;
import es.brasatech.fastbite.application.tenant.NifTrialPort;
import es.brasatech.fastbite.domain.tenant.BillingAccount;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TrialReminderJobTest {

    private static final Instant TRIAL_START = Instant.parse("2026-11-01T10:00:00Z");
    private static final Instant TRIAL_END = TRIAL_START.plus(30, ChronoUnit.DAYS);

    private final BillingPort billing = mock(BillingPort.class);
    private final AccountMailOutboxPort outbox = mock(AccountMailOutboxPort.class);
    private final AtomicReference<BillingAccount> state = new AtomicReference<>(
            new BillingAccount("bistro", "alice", "bk1", TRIAL_START, "LOCAL_TRIAL", null, null, 0, 0, false, null, null, 0, 0));

    private TrialReminderJob job(Instant now, String environment, NifTrialPort nifTrials) {
        when(billing.findAll()).thenAnswer(inv -> List.of(state.get()));
        // Mirrors the JDBC adapter: the stamp is written in the same transaction as the queued email.
        when(outbox.enqueueTrialReminder(eq("bistro"), anyString(), any(), anyString(), any())).thenAnswer(inv -> {
            String purpose = inv.getArgument(1);
            Instant at = inv.getArgument(4);
            BillingAccount current = state.get();
            state.set("TRIAL_REMINDER_1D".equals(purpose)
                    ? current.withTrialReminders(current.trialReminder7dSentAt(), at)
                    : current.withTrialReminders(at, current.trialReminder1dSentAt()));
            return true;
        });
        return new TrialReminderJob(billing, outbox, new PlatformEnvironment(environment), false,
                Clock.fixed(now, ZoneOffset.UTC), nifTrials);
    }

    @Test
    void queuesTheSevenDayAndTheOneDayReminderOnceEach() {
        Instant tenDaysBefore = TRIAL_END.minus(10, ChronoUnit.DAYS);
        assertThat(job(tenDaysBefore, "production", null).run(tenDaysBefore.plusSeconds(60))).isZero();

        Instant sixDaysBefore = TRIAL_END.minus(6, ChronoUnit.DAYS).minus(1, ChronoUnit.HOURS);
        TrialReminderJob week = job(sixDaysBefore, "production", null);
        assertThat(week.run(sixDaysBefore.plusSeconds(60))).isEqualTo(1);
        assertThat(week.run(sixDaysBefore.plusSeconds(60))).isZero();
        verify(outbox, times(1)).enqueueTrialReminder(eq("bistro"), eq("TRIAL_REMINDER_7D"), eq(TRIAL_END),
                eq("days=7;date=01/12/2026"), any());

        Instant hoursBefore = TRIAL_END.minus(20, ChronoUnit.HOURS);
        TrialReminderJob last = job(hoursBefore, "production", null);
        assertThat(last.run(hoursBefore.plusSeconds(60))).isEqualTo(1);
        assertThat(last.run(hoursBefore.plusSeconds(60))).isZero();
        verify(outbox, times(1)).enqueueTrialReminder(eq("bistro"), eq("TRIAL_REMINDER_1D"), eq(TRIAL_END),
                eq("days=1;date=01/12/2026"), any());
    }

    @Test
    void anExtendedTrialIsRemindedAgainBeforeItsNewEnd() {
        Instant sixDaysBefore = TRIAL_END.minus(6, ChronoUnit.DAYS);
        job(sixDaysBefore, "production", null).run(sixDaysBefore.plusSeconds(60));
        // An administrator granted 14 more days: the row carries the new (NIF) trial start.
        state.set(state.get().withTrialStartedAt(TRIAL_START.plus(14, ChronoUnit.DAYS)));
        Instant newEnd = TRIAL_END.plus(14, ChronoUnit.DAYS);
        Instant sixDaysBeforeNewEnd = newEnd.minus(6, ChronoUnit.DAYS);
        assertThat(job(sixDaysBeforeNewEnd, "production", null).run(sixDaysBeforeNewEnd.plusSeconds(60))).isEqualTo(1);
        verify(outbox).enqueueTrialReminder(eq("bistro"), eq("TRIAL_REMINDER_7D"), eq(newEnd), anyString(), any());
    }

    @Test
    void usesTheSharedNifTrialEndAndNeverRunsOutsideProduction() {
        NifTrialPort nifTrials = mock(NifTrialPort.class);
        Instant sharedEnd = TRIAL_END.plus(2, ChronoUnit.DAYS);
        when(nifTrials.findNifForTenant("bistro")).thenReturn(Optional.of("B12345678"));
        when(nifTrials.findByNif("B12345678")).thenReturn(Optional.of(
                new NifTrialPort.NifTrial("B12345678", sharedEnd.minus(30, ChronoUnit.DAYS), sharedEnd)));
        Instant now = TRIAL_END.minus(5, ChronoUnit.DAYS);

        assertThat(job(now, "sandbox", nifTrials).run(now.plusSeconds(60))).isZero();
        verifyNoInteractions(outbox);

        assertThat(job(now, "production", nifTrials).run(now.plusSeconds(60))).isEqualTo(1);
        verify(outbox).enqueueTrialReminder(eq("bistro"), eq("TRIAL_REMINDER_7D"), eq(sharedEnd), eq("days=7;date=03/12/2026"), any());
    }

    @Test
    void skipsSubscribedClosedAndNotStartedLocations() {
        Instant now = TRIAL_END.minus(3, ChronoUnit.DAYS);
        long periodEnd = now.plus(20, ChronoUnit.DAYS).getEpochSecond();
        state.set(state.get().subscribed("cus", "sub", "active", periodEnd, 0, false));
        assertThat(job(now, "production", null).run(now.plusSeconds(60))).isZero();
        state.set(new BillingAccount("bistro", "alice", "bk1", null, "LOCAL_TRIAL", null, null, 0, 0, false, null, null, 0, 0));
        assertThat(job(now, "production", null).run(now.plusSeconds(60))).isZero();
        verify(outbox, never()).enqueueTrialReminder(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void stopsAtTheDeadline() {
        Instant now = TRIAL_END.minus(3, ChronoUnit.DAYS);
        assertThat(job(now, "production", null).run(now)).isZero();
        verify(outbox, never()).enqueueTrialReminder(anyString(), anyString(), any(), anyString(), any());
    }
}
