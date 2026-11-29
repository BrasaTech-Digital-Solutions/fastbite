package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.application.platform.PlatformEnvironment;
import es.brasatech.fastbite.application.tenant.StripeWebhookEventPort;
import es.brasatech.fastbite.service.ContractLifecycleJob;
import es.brasatech.fastbite.service.FiscalIssuerBackfillJob;
import es.brasatech.fastbite.service.SandboxProvisioningJob;
import es.brasatech.fastbite.service.TrialReminderJob;
import es.brasatech.fastbite.service.VerifactuSubmissionJob;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class InternalJobsTrialReminderTest {

    private static final String SECRET = "a-jobs-secret-of-at-least-thirty-two-characters";
    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00Z");

    private final SandboxProvisioningJob provisioning = mock(SandboxProvisioningJob.class);
    private final VerifactuSubmissionJob verifactu = mock(VerifactuSubmissionJob.class);
    private final FiscalIssuerBackfillJob backfill = mock(FiscalIssuerBackfillJob.class);
    private final TrialReminderJob trialReminders = mock(TrialReminderJob.class);
    private final StripeWebhookEventPort webhookEvents = mock(StripeWebhookEventPort.class);

    private InternalJobsController controller(String environment) {
        when(verifactu.run(any())).thenReturn(new VerifactuSubmissionJob.Summary(0, 0, 0));
        var controller = new InternalJobsController(provisioning, verifactu, backfill, (ContractLifecycleJob) null,
                null, null, null, null, null, null, SECRET, Clock.fixed(NOW, ZoneOffset.UTC));
        controller.setPlatformEnvironment(new PlatformEnvironment(environment));
        controller.setTrialReminderJob(trialReminders);
        controller.setStripeWebhookEvents(webhookEvents);
        return controller;
    }

    @Test
    void productionRunsTrialRemindersWithinTheDeadlineAndPurgesOldWebhookEvents() {
        assertThat(controller("production").run(SECRET).getStatusCode().is2xxSuccessful()).isTrue();
        verify(trialReminders).run(NOW.plus(VerifactuSubmissionJob.TIME_BUDGET));
        verify(webhookEvents).purgeOlderThan(NOW.minus(StripeWebhookEventPort.RETENTION));
    }

    @Test
    void theSandboxNeverSendsTrialReminders() {
        controller("sandbox").run(SECRET);
        verify(trialReminders, never()).run(any());
        verify(webhookEvents).purgeOlderThan(NOW.minus(StripeWebhookEventPort.RETENTION));
    }
}
